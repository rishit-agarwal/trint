package com.tip.audit.service;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Recomputes ledger integrity and reports mismatches.
 *
 * <p>This is what produces the reconciliation-accuracy figure. It is deliberately a set of
 * independent structural checks rather than one aggregate number, because "99.9% reconciled" hides
 * which invariant broke, and each of these has a different cause and a different fix.
 *
 * <p>Every check is expressed as "count of rows that should not exist". Zero everywhere means the
 * ledger is internally consistent and the audit trail accounts for every event.
 */
@Service
public class ReconciliationService {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationService.class);

    private final JdbcTemplate jdbc;
    private final AtomicLong mismatches = new AtomicLong();
    private final AtomicLong checked = new AtomicLong();

    public ReconciliationService(JdbcTemplate jdbc, MeterRegistry registry) {
        this.jdbc = jdbc;
        Gauge.builder("tip_reconciliation_mismatches", mismatches, AtomicLong::get)
                .description("Ledger integrity violations found by the last reconciliation run")
                .register(registry);
        Gauge.builder("tip_reconciliation_checked_total", checked, AtomicLong::get)
                .description("Journal entries examined by the last reconciliation run")
                .register(registry);
    }

    /** One structural invariant and how many rows currently violate it. */
    public record Check(String name, String description, long violations, List<String> sample) {}

    public Map<String, Object> reconcile() {
        long entries = countOf("SELECT count(*) FROM journal_entries");
        checked.set(entries);

        List<Check> checks = List.of(
                check("balanced_entries",
                        "Every journal entry's debits equal its credits",
                        """
                        SELECT count(*) FROM (
                          SELECT entry_id FROM journal_lines GROUP BY entry_id
                          HAVING SUM(amount_minor) FILTER (WHERE direction='DEBIT')
                              <> SUM(amount_minor) FILTER (WHERE direction='CREDIT')) q
                        """,
                        """
                        SELECT entry_id::text FROM journal_lines GROUP BY entry_id
                        HAVING SUM(amount_minor) FILTER (WHERE direction='DEBIT')
                            <> SUM(amount_minor) FILTER (WHERE direction='CREDIT')
                        LIMIT 10
                        """),

                check("two_lines_per_entry",
                        "Every entry has exactly two journal lines",
                        """
                        SELECT count(*) FROM (
                          SELECT entry_id FROM journal_lines GROUP BY entry_id
                          HAVING count(*) <> 2) q
                        """,
                        """
                        SELECT entry_id::text FROM journal_lines GROUP BY entry_id
                        HAVING count(*) <> 2 LIMIT 10
                        """),

                check("no_orphan_lines",
                        "Every journal line belongs to an existing entry",
                        """
                        SELECT count(*) FROM journal_lines l
                         WHERE NOT EXISTS (SELECT 1 FROM journal_entries e WHERE e.id = l.entry_id)
                        """,
                        """
                        SELECT l.id::text FROM journal_lines l
                         WHERE NOT EXISTS (SELECT 1 FROM journal_entries e WHERE e.id = l.entry_id)
                         LIMIT 10
                        """),

                check("no_unposted_entries",
                        "Every entry has lines; a header with no postings moved no money",
                        """
                        SELECT count(*) FROM journal_entries e
                         WHERE NOT EXISTS (SELECT 1 FROM journal_lines l WHERE l.entry_id = e.id)
                        """,
                        """
                        SELECT e.transaction_id FROM journal_entries e
                         WHERE NOT EXISTS (SELECT 1 FROM journal_lines l WHERE l.entry_id = e.id)
                         LIMIT 10
                        """),

                check("unique_transaction_ids",
                        "No transaction was posted twice",
                        """
                        SELECT count(*) FROM (
                          SELECT transaction_id FROM journal_entries
                          GROUP BY transaction_id HAVING count(*) > 1) q
                        """,
                        """
                        SELECT transaction_id FROM journal_entries
                        GROUP BY transaction_id HAVING count(*) > 1 LIMIT 10
                        """),

                // The audit trail must account for every committed entry. A gap
                // here means an event was lost between the ledger and the audit
                // log -- exactly what the outbox exists to prevent.
                check("audit_covers_ledger",
                        "Every committed entry appears in the audit log",
                        """
                        SELECT count(*) FROM journal_entries e
                         WHERE NOT EXISTS (
                           SELECT 1 FROM audit_log a
                            WHERE a.event_type = 'LEDGER_EVENT'
                              AND a.payload->>'transactionId' = e.transaction_id)
                        """,
                        """
                        SELECT e.transaction_id FROM journal_entries e
                         WHERE NOT EXISTS (
                           SELECT 1 FROM audit_log a
                            WHERE a.event_type = 'LEDGER_EVENT'
                              AND a.payload->>'transactionId' = e.transaction_id)
                         LIMIT 10
                        """),

                check("no_nonpositive_amounts",
                        "Every posting is a positive amount",
                        "SELECT count(*) FROM journal_lines WHERE amount_minor <= 0",
                        "SELECT id::text FROM journal_lines WHERE amount_minor <= 0 LIMIT 10"));

        long total = checks.stream().mapToLong(Check::violations).sum();
        mismatches.set(total);

        long pendingOutbox = countOf("SELECT count(*) FROM outbox WHERE published_at IS NULL");

        // Accuracy is expressed against entries examined. With zero entries it is
        // reported as 100% rather than dividing by zero -- an empty ledger is
        // trivially consistent.
        double accuracy = entries == 0 ? 100.0 : 100.0 * (entries - total) / entries;

        if (total > 0) {
            log.error("Reconciliation found {} violations across {} entries", total, entries);
        }

        return Map.of(
                "mismatches", total,
                "entriesChecked", entries,
                "accuracyPercent", String.format("%.3f", accuracy),
                "outboxPending", pendingOutbox,
                "auditLogRows", countOf("SELECT count(*) FROM audit_log"),
                "deadLetters", countOf(
                        "SELECT count(*) FROM audit_log WHERE event_type = 'DEAD_LETTER'"),
                "checks", checks);
    }

    private Check check(String name, String description, String countSql, String sampleSql) {
        long violations = countOf(countSql);
        List<String> sample = violations == 0
                ? List.of()
                : jdbc.queryForList(sampleSql, String.class);
        return new Check(name, description, violations, sample);
    }

    private long countOf(String sql) {
        Long n = jdbc.queryForObject(sql, Long.class);
        return n == null ? 0 : n;
    }
}
