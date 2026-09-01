package com.tip.audit;

import static org.assertj.core.api.Assertions.assertThat;

import com.tip.audit.service.AuditService;
import com.tip.audit.service.ReconciliationService;
import com.tip.avro.Direction;
import com.tip.avro.JournalLine;
import com.tip.avro.LedgerEvent;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Audit trail and reconciliation, against real PostgreSQL.
 *
 * <p>Two things are under test here and they matter for different reasons. The audit log must
 * dedupe correctly, because outbox delivery is at-least-once by construction and the same event
 * <b>will</b> arrive twice. And reconciliation must actually detect a broken ledger — a checker
 * that always returns "0 mismatches" is worse than no checker, because it manufactures confidence.
 * Several tests below deliberately corrupt the ledger to confirm the checks fire.
 */
@Testcontainers
class AuditServiceTest {

    @Container
    @SuppressWarnings("resource") // closed by the Testcontainers extension
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:16-alpine")
                    .withDatabaseName("tip").withUsername("tip").withPassword("tip");

    private static JdbcTemplate jdbc;
    private static TransactionTemplate txTemplate;
    private static AuditService audit;
    private static ReconciliationService reconciliation;
    private static MeterRegistry registry;

    @BeforeAll
    static void setUp() {
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setUrl(POSTGRES.getJdbcUrl());
        ds.setUser(POSTGRES.getUsername());
        ds.setPassword(POSTGRES.getPassword());

        // The ledger owns the schema; audit-service reads and appends to it.
        Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();

        jdbc = new JdbcTemplate((DataSource) ds);
        txTemplate = new TransactionTemplate(new DataSourceTransactionManager(ds));
        registry = new SimpleMeterRegistry();
        audit = new AuditService(jdbc, registry);
        reconciliation = new ReconciliationService(jdbc, registry);
    }

    @BeforeEach
    void clean() {
        jdbc.execute("DELETE FROM journal_lines");
        jdbc.execute("DELETE FROM journal_entries");
        jdbc.execute("DELETE FROM audit_log");
        jdbc.execute("DELETE FROM processed_messages");
        jdbc.execute("DELETE FROM outbox");
        jdbc.execute("DELETE FROM accounts WHERE account_type IN ('CUSTOMER','MERCHANT')");
    }

    private static LedgerEvent event(String eventId, String transactionId) {
        return LedgerEvent.newBuilder()
                .setEventId(eventId)
                .setEntryId(1L)
                .setTransactionId(transactionId)
                .setAccountRef("acct-1")
                .setAmountMinor(6850L)
                .setDecision("APPROVE")
                .setCommittedAtMillis(Instant.now())
                .setLines(List.of(
                        JournalLine.newBuilder().setLineId(1L).setAccountRef("acct-1")
                                .setDirection(Direction.DEBIT).setAmountMinor(6850L).build(),
                        JournalLine.newBuilder().setLineId(2L).setAccountRef("merch-1")
                                .setDirection(Direction.CREDIT).setAmountMinor(6850L).build()))
                .build();
    }

    private AuditService.Outcome record(LedgerEvent e, int partition, long offset) {
        return txTemplate.execute(s ->
                audit.recordLedgerEvent(e, "ledger.events", partition, offset));
    }

    private long count(String sql) {
        Long n = jdbc.queryForObject(sql, Long.class);
        return n == null ? 0 : n;
    }

    /**
     * Insert a committed entry with balanced lines, as the ledger would.
     *
     * <p>The two journal lines must be written inside <b>one</b> transaction. {@code
     * assert_balanced_entry()} is DEFERRABLE INITIALLY DEFERRED, so it fires at COMMIT — and in
     * autocommit each statement is its own transaction, meaning the DEBIT would commit alone and
     * trip the trigger with credits=0 before the CREDIT is ever inserted. Seeding through
     * {@code txTemplate} is what the ledger itself does, and it is the only way the balanced pair
     * is ever visible to the constraint as a pair.
     */
    private long seedEntry(String transactionId, long amount) {
        Long entryId = txTemplate.execute(s -> {
            Long custId = jdbc.queryForObject(
                    "INSERT INTO accounts (account_ref, account_type) VALUES (?, 'CUSTOMER') "
                            + "ON CONFLICT (account_ref) DO UPDATE SET account_ref = EXCLUDED.account_ref "
                            + "RETURNING id",
                    Long.class, "cust-" + transactionId);
            Long merchId = jdbc.queryForObject(
                    "INSERT INTO accounts (account_ref, account_type) VALUES (?, 'MERCHANT') "
                            + "ON CONFLICT (account_ref) DO UPDATE SET account_ref = EXCLUDED.account_ref "
                            + "RETURNING id",
                    Long.class, "merch-" + transactionId);
            Long id = jdbc.queryForObject(
                    "INSERT INTO journal_entries (transaction_id, event_time, decision) "
                            + "VALUES (?, now(), 'APPROVE') RETURNING id",
                    Long.class, transactionId);
            jdbc.update("INSERT INTO journal_lines (entry_id, account_id, direction, amount_minor) "
                    + "VALUES (?, ?, 'DEBIT', ?)", id, custId, amount);
            jdbc.update("INSERT INTO journal_lines (entry_id, account_id, direction, amount_minor) "
                    + "VALUES (?, ?, 'CREDIT', ?)", id, merchId, amount);
            return id;
        });
        return entryId == null ? 0L : entryId;
    }

    @Nested
    @DisplayName("Append-only audit log")
    class Appending {

        @Test
        @DisplayName("records a ledger event")
        void recordsEvent() {
            assertThat(record(event("e1", "tx1"), 0, 100))
                    .isEqualTo(AuditService.Outcome.RECORDED);
            assertThat(count("SELECT count(*) FROM audit_log")).isEqualTo(1);
        }

        @Test
        @DisplayName("stores the payload as queryable JSONB")
        void payloadIsQueryable() {
            record(event("e2", "tx2"), 0, 101);
            String txId = jdbc.queryForObject(
                    "SELECT payload->>'transactionId' FROM audit_log WHERE event_id='e2'",
                    String.class);
            assertThat(txId).isEqualTo("tx2");
        }

        @Test
        @DisplayName("records a dead letter with its failure reason")
        void recordsDeadLetter() {
            txTemplate.execute(s -> audit.recordDeadLetter(
                    "tx-poison", "amountMinor must be positive",
                    "transactions.scored.DLT", 0, 5));
            assertThat(count(
                    "SELECT count(*) FROM audit_log WHERE event_type='DEAD_LETTER'")).isEqualTo(1);
            String reason = jdbc.queryForObject(
                    "SELECT payload->>'reason' FROM audit_log WHERE event_type='DEAD_LETTER'",
                    String.class);
            assertThat(reason).contains("positive");
        }
    }

    @Nested
    @DisplayName("Deduplication")
    class Dedupe {

        @Test
        @DisplayName("the same Kafka record redelivered is dropped")
        void sameOffsetDropped() {
            // The ordinary at-least-once case: consumer crashed after the write,
            // before the ack.
            assertThat(record(event("e3", "tx3"), 0, 200))
                    .isEqualTo(AuditService.Outcome.RECORDED);
            assertThat(record(event("e3", "tx3"), 0, 200))
                    .isEqualTo(AuditService.Outcome.DUPLICATE);
            assertThat(count("SELECT count(*) FROM audit_log")).isEqualTo(1);
        }

        @Test
        @DisplayName("the same event republished at a NEW offset is still dropped")
        void sameEventNewOffsetDropped() {
            // This is why event_id UNIQUE is not redundant with the offset key.
            // The relay republishes after crashing between the Kafka send and the
            // published_at update: same eventId, brand new offset.
            assertThat(record(event("e4", "tx4"), 0, 300))
                    .isEqualTo(AuditService.Outcome.RECORDED);
            assertThat(record(event("e4", "tx4"), 0, 999))
                    .isEqualTo(AuditService.Outcome.DUPLICATE);
            assertThat(count("SELECT count(*) FROM audit_log")).isEqualTo(1);
        }

        @Test
        @DisplayName("the same offset on a different partition is a different record")
        void differentPartitionIsDistinct() {
            record(event("e5", "tx5"), 0, 400);
            record(event("e6", "tx6"), 1, 400);
            assertThat(count("SELECT count(*) FROM audit_log")).isEqualTo(2);
        }

        @Test
        @DisplayName("a redelivery still marks the offset processed")
        void duplicateStillMarksProcessed() {
            // Otherwise the same message would be re-examined on every restart.
            record(event("e7", "tx7"), 0, 500);
            record(event("e7", "tx7"), 0, 501);
            assertThat(count(
                    "SELECT count(*) FROM processed_messages WHERE offset_val IN (500,501)"))
                    .isEqualTo(2);
        }

        @Test
        @DisplayName("dropped duplicates are counted")
        void duplicatesCounted() {
            MeterRegistry local = new SimpleMeterRegistry();
            AuditService svc = new AuditService(jdbc, local);
            txTemplate.execute(s -> svc.recordLedgerEvent(event("e8", "tx8"), "ledger.events", 0, 600));
            txTemplate.execute(s -> svc.recordLedgerEvent(event("e8", "tx8"), "ledger.events", 0, 600));
            assertThat(local.get("tip_audit_duplicates_dropped_total").counter().count())
                    .isEqualTo(1.0);
        }
    }

    @Nested
    @DisplayName("Reconciliation")
    class Reconcile {

        @Test
        @DisplayName("an empty ledger reconciles cleanly")
        void emptyLedgerIsClean() {
            Map<String, Object> result = reconciliation.reconcile();
            assertThat(result.get("mismatches")).isEqualTo(0L);
            assertThat(result.get("entriesChecked")).isEqualTo(0L);
        }

        @Test
        @DisplayName("a healthy ledger reports zero mismatches and 100%")
        void healthyLedgerIsClean() {
            for (int i = 0; i < 10; i++) {
                long id = seedEntry("tx-ok-" + i, 100 + i);
                record(event("ev-ok-" + i, "tx-ok-" + i), 0, 1000 + i);
            }
            Map<String, Object> result = reconciliation.reconcile();
            assertThat(result.get("mismatches")).isEqualTo(0L);
            assertThat(result.get("entriesChecked")).isEqualTo(10L);
            assertThat(result.get("accuracyPercent")).isEqualTo("100.000");
        }

        @Test
        @DisplayName("detects an entry with no postings")
        void detectsUnpostedEntry() {
            // A header with no lines moved no money. A checker that missed this
            // would report a clean ledger while a transaction silently vanished.
            jdbc.update("INSERT INTO journal_entries (transaction_id, event_time, decision) "
                    + "VALUES ('tx-empty', now(), 'APPROVE')");
            Map<String, Object> result = reconciliation.reconcile();
            assertThat((Long) result.get("mismatches")).isPositive();

            @SuppressWarnings("unchecked")
            List<ReconciliationService.Check> checks =
                    (List<ReconciliationService.Check>) result.get("checks");
            assertThat(checks).anyMatch(
                    c -> c.name().equals("no_unposted_entries") && c.violations() > 0);
        }

        @Test
        @DisplayName("detects an entry missing from the audit trail")
        void detectsAuditGap() {
            // The failure the outbox exists to prevent: money moved, but the
            // event never reached downstream.
            seedEntry("tx-unaudited", 500);
            Map<String, Object> result = reconciliation.reconcile();

            @SuppressWarnings("unchecked")
            List<ReconciliationService.Check> checks =
                    (List<ReconciliationService.Check>) result.get("checks");
            assertThat(checks).anyMatch(
                    c -> c.name().equals("audit_covers_ledger") && c.violations() > 0);
        }

        @Test
        @DisplayName("reports a sample of offending rows, not just a count")
        void reportsSample() {
            // "3 mismatches" is not actionable. The sample is what makes the
            // report usable at 3am.
            seedEntry("tx-sample", 100);
            Map<String, Object> result = reconciliation.reconcile();

            @SuppressWarnings("unchecked")
            List<ReconciliationService.Check> checks =
                    (List<ReconciliationService.Check>) result.get("checks");
            assertThat(checks).filteredOn(c -> c.violations() > 0)
                    .allSatisfy(c -> assertThat(c.sample()).isNotEmpty());
        }

        @Test
        @DisplayName("reports outbox backlog alongside integrity")
        void reportsOutboxBacklog() {
            jdbc.update("INSERT INTO outbox (aggregate_type, aggregate_id, event_type, payload) "
                    + "VALUES ('LEDGER_ENTRY', '1', 'LedgerEvent', ?)", (Object) new byte[] {1});
            assertThat((Long) reconciliation.reconcile().get("outboxPending")).isEqualTo(1L);
        }

        @Test
        @DisplayName("counts dead letters separately from integrity violations")
        void countsDeadLetters() {
            // A dead letter is a rejected message, not a broken ledger. Conflating
            // them would make a working poison-message defence look like corruption.
            txTemplate.execute(s -> audit.recordDeadLetter(
                    "tx-dead", "negative amount", "transactions.scored.DLT", 0, 1));
            Map<String, Object> result = reconciliation.reconcile();
            assertThat(result.get("deadLetters")).isEqualTo(1L);
            assertThat(result.get("mismatches")).isEqualTo(0L);
        }

        @Test
        @DisplayName("every check names itself and explains what it means")
        void checksAreSelfDescribing() {
            @SuppressWarnings("unchecked")
            List<ReconciliationService.Check> checks =
                    (List<ReconciliationService.Check>) reconciliation.reconcile().get("checks");
            assertThat(checks).isNotEmpty();
            assertThat(checks).allSatisfy(c -> {
                assertThat(c.name()).isNotBlank();
                assertThat(c.description()).isNotBlank();
            });
        }

        @Test
        @DisplayName("exposes mismatches as a gauge for alerting")
        void exposesGauge() {
            MeterRegistry local = new SimpleMeterRegistry();
            ReconciliationService svc = new ReconciliationService(jdbc, local);
            svc.reconcile();
            assertThat(local.get("tip_reconciliation_mismatches").gauge()).isNotNull();
        }
    }
}
