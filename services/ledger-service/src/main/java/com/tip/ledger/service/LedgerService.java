package com.tip.ledger.service;

import com.tip.avro.Decision;
import com.tip.avro.JournalLine;
import com.tip.avro.LedgerEvent;
import com.tip.avro.ScoredTransaction;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.apache.avro.io.BinaryEncoder;
import org.apache.avro.io.EncoderFactory;
import org.apache.avro.specific.SpecificDatumWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Posts a scored transaction to the ledger as a balanced double-entry journal entry.
 *
 * <p>Everything in {@link #post} runs in <b>one database transaction</b>: the journal entry, both
 * journal lines, and the outbox row. Either all of it commits or none of it does. That atomicity
 * is the whole point — it is what makes it impossible for money to move without a corresponding
 * event being durably queued for downstream.
 *
 * <p>Two subtleties worth knowing before reading the code:
 *
 * <ul>
 *   <li>The double-entry constraint trigger is <b>deferred</b>, so an imbalance is legal mid
 *       transaction and the violation surfaces from {@code COMMIT}, not from the {@code INSERT}.
 *   <li>A duplicate {@code transaction_id} is an <b>expected</b> outcome, not an error. The relay
 *       delivers at-least-once and consumers get redelivered after a crash, so duplicates will
 *       arrive. They are caught, counted, and acked.
 * </ul>
 */
@Service
public class LedgerService {

    private static final Logger log = LoggerFactory.getLogger(LedgerService.class);

    /** Singleton system accounts, seeded by migration V1. */
    private static final String SUSPENSE = "SYSTEM_SUSPENSE";
    private static final String FRAUD_RESERVE = "SYSTEM_FRAUD_RESERVE";

    private final JdbcTemplate jdbc;
    private final MeterRegistry registry;
    private final Counter commits;
    private final Counter duplicatesSuppressed;
    private final Counter unbalancedRejections;
    private final Timer commitTimer;
    private final Timer e2eLatency;

    public LedgerService(JdbcTemplate jdbc, MeterRegistry registry) {
        this.jdbc = jdbc;
        this.registry = registry;
        this.commits = Counter.builder("tip_ledger_commits_total")
                .description("Journal entries successfully committed").register(registry);
        this.duplicatesSuppressed = Counter.builder("tip_ledger_duplicates_suppressed_total")
                .description("Redelivered transactions rejected by the idempotency constraint")
                .register(registry);
        this.unbalancedRejections = Counter.builder("tip_ledger_unbalanced_rejections_total")
                .description("Entries rejected by the deferred double-entry trigger")
                .register(registry);
        this.commitTimer = Timer.builder("tip_ledger_commit_duration_seconds")
                .description("Time to commit one journal entry")
                .publishPercentileHistogram().register(registry);
        this.e2eLatency = Timer.builder("tip_e2e_latency_seconds")
                .description("Publish to ledger commit, end to end")
                .publishPercentileHistogram()
                // Explicit buckets: the Micrometer defaults do not resolve a p99
                // anywhere near the range this pipeline actually operates in.
                .serviceLevelObjectives(
                        java.time.Duration.ofMillis(10), java.time.Duration.ofMillis(25),
                        java.time.Duration.ofMillis(50), java.time.Duration.ofMillis(100),
                        java.time.Duration.ofMillis(250), java.time.Duration.ofMillis(500),
                        java.time.Duration.ofSeconds(1), java.time.Duration.ofMillis(2500),
                        java.time.Duration.ofSeconds(5), java.time.Duration.ofSeconds(10))
                .register(registry);
    }

    /** Outcome of a posting attempt, so the caller can distinguish new work from a redelivery. */
    public enum Outcome { COMMITTED, DUPLICATE_SUPPRESSED }

    /**
     * Post one scored transaction. Idempotent: posting the same {@code transactionId} twice
     * commits once and reports {@link Outcome#DUPLICATE_SUPPRESSED} the second time.
     */
    @Transactional
    public Outcome post(ScoredTransaction tx) {
        long start = System.nanoTime();

        Long entryId;
        try {
            entryId = insertEntry(tx);
        } catch (DuplicateKeyException e) {
            // Expected, not exceptional. The relay is at-least-once and a consumer
            // can be redelivered after a crash, so this WILL happen; the unique
            // constraint is what makes it harmless.
            duplicatesSuppressed.increment();
            log.debug("Duplicate transaction {} suppressed", tx.getTransactionId());
            return Outcome.DUPLICATE_SUPPRESSED;
        }

        Posting posting = postingFor(tx);
        long debitAccount = resolveAccount(tx.getAccountRef(), "CUSTOMER");
        long creditAccount = resolveAccount(posting.creditRef(), posting.creditType());

        insertLine(entryId, debitAccount, "DEBIT", tx.getAmountMinor());
        insertLine(entryId, creditAccount, "CREDIT", tx.getAmountMinor());

        insertOutbox(entryId, tx, posting);

        commits.increment();
        commitTimer.record(System.nanoTime() - start, TimeUnit.NANOSECONDS);

        // eventTimeMillis is stamped at produce time and carried through every
        // schema, which is what makes this measurable at all.
        long ageMillis = System.currentTimeMillis() - tx.getEventTimeMillis().toEpochMilli();
        if (ageMillis >= 0) {
            e2eLatency.record(ageMillis, TimeUnit.MILLISECONDS);
        }
        return Outcome.COMMITTED;
    }

    /** Which account the credit side lands on, per the decision. */
    private record Posting(String creditRef, String creditType) {}

    private Posting postingFor(ScoredTransaction tx) {
        Decision decision = tx.getDecision();
        return switch (decision) {
            // A completed settlement: the merchant is paid.
            case APPROVE -> new Posting(tx.getMerchantRef(), "MERCHANT");
            // Declined: funds are held against fraud rather than paid out.
            case DECLINE -> new Posting(FRAUD_RESERVE, "FRAUD_RESERVE");
            // Neither settled nor refused. SUSPENSE is where a decision that has
            // not been made yet belongs -- including DEGRADED, where the model was
            // unavailable and the transaction was posted anyway rather than dropped.
            case REVIEW, DEGRADED -> new Posting(SUSPENSE, "SUSPENSE");
        };
    }

    private Long insertEntry(ScoredTransaction tx) {
        return jdbc.queryForObject(
                """
                INSERT INTO journal_entries
                    (transaction_id, event_time, risk_score, decision, model_version)
                VALUES (?, ?, ?, ?, ?)
                RETURNING id
                """,
                Long.class,
                tx.getTransactionId(),
                java.sql.Timestamp.from(tx.getEventTimeMillis()),
                tx.getRiskScore(),
                tx.getDecision().name(),
                tx.getModelVersion());
    }

    /**
     * Find or create an account.
     *
     * <p>{@code ON CONFLICT DO NOTHING} then select: two consumer threads can race on the same
     * derived account ref, and this makes the loser take the winner's row rather than fail.
     */
    private long resolveAccount(String accountRef, String accountType) {
        jdbc.update(
                "INSERT INTO accounts (account_ref, account_type) VALUES (?, ?) "
                        + "ON CONFLICT (account_ref) DO NOTHING",
                accountRef, accountType);
        return jdbc.queryForObject(
                "SELECT id FROM accounts WHERE account_ref = ?", Long.class, accountRef);
    }

    private void insertLine(long entryId, long accountId, String direction, long amountMinor) {
        jdbc.update(
                "INSERT INTO journal_lines (entry_id, account_id, direction, amount_minor) "
                        + "VALUES (?, ?, ?, ?)",
                entryId, accountId, direction, amountMinor);
    }

    /**
     * Queue the event for publication, in this same transaction.
     *
     * <p>Never publishes to Kafka from here. A Kafka send inside a database transaction cannot be
     * rolled back, so a later failure in this method would leave an event describing a commit that
     * never happened.
     */
    private void insertOutbox(long entryId, ScoredTransaction tx, Posting posting) {
        LedgerEvent event = LedgerEvent.newBuilder()
                .setEventId(UUID.randomUUID().toString())
                .setEntryId(entryId)
                .setTransactionId(tx.getTransactionId())
                .setAccountRef(tx.getAccountRef())
                .setAmountMinor(tx.getAmountMinor())
                .setDecision(tx.getDecision().name())
                .setCommittedAtMillis(Instant.now())
                .setLines(List.of(
                        JournalLine.newBuilder()
                                .setLineId(1L)
                                .setAccountRef(tx.getAccountRef())
                                .setDirection(com.tip.avro.Direction.DEBIT)
                                .setAmountMinor(tx.getAmountMinor())
                                .build(),
                        JournalLine.newBuilder()
                                .setLineId(2L)
                                .setAccountRef(posting.creditRef())
                                .setDirection(com.tip.avro.Direction.CREDIT)
                                .setAmountMinor(tx.getAmountMinor())
                                .build()))
                .build();

        jdbc.update(
                "INSERT INTO outbox (aggregate_type, aggregate_id, event_type, payload) "
                        + "VALUES ('LEDGER_ENTRY', ?, 'LedgerEvent', ?)",
                String.valueOf(entryId), encode(event));
    }

    static byte[] encode(LedgerEvent event) {
        try {
            var out = new ByteArrayOutputStream();
            BinaryEncoder encoder = EncoderFactory.get().binaryEncoder(out, null);
            new SpecificDatumWriter<>(LedgerEvent.class).write(event, encoder);
            encoder.flush();
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("Could not encode LedgerEvent", e);
        }
    }

    /** Called by the listener when the deferred trigger rejects an entry at commit. */
    public void countUnbalancedRejection() {
        unbalancedRejections.increment();
    }

    public MeterRegistry registry() {
        return registry;
    }
}
