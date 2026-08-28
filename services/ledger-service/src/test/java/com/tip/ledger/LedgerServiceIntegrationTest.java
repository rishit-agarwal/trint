package com.tip.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import com.tip.avro.Decision;
import com.tip.avro.ScoredTransaction;
import com.tip.ledger.service.LedgerService;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.HashMap;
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
 * Ledger posting behaviour against real PostgreSQL.
 *
 * <p>{@code MigrationSchemaTest} proves the schema enforces its invariants. This proves the
 * <b>service</b> behaves correctly on top of them: that it posts balanced entries, that it
 * recognises a duplicate rather than failing on it, that the outbox row commits atomically with
 * the entry, and that each decision routes to the right counterparty account.
 *
 * <p>The posting is transactional, so these tests drive it through a {@link TransactionTemplate}
 * rather than relying on a Spring context — the transaction boundary is the thing under test and
 * making it explicit keeps that visible.
 */
@Testcontainers
class LedgerServiceIntegrationTest {

    @Container
    @SuppressWarnings("resource") // closed by the Testcontainers extension
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:16-alpine")
                    .withDatabaseName("tip").withUsername("tip").withPassword("tip");

    private static JdbcTemplate jdbc;
    private static TransactionTemplate txTemplate;
    private static LedgerService ledger;
    private static MeterRegistry registry;

    @BeforeAll
    static void setUp() {
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setUrl(POSTGRES.getJdbcUrl());
        ds.setUser(POSTGRES.getUsername());
        ds.setPassword(POSTGRES.getPassword());

        Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();

        jdbc = new JdbcTemplate((DataSource) ds);
        txTemplate = new TransactionTemplate(new DataSourceTransactionManager(ds));
        registry = new SimpleMeterRegistry();
        ledger = new LedgerService(jdbc, registry);
    }

    @BeforeEach
    void clean() {
        jdbc.execute("DELETE FROM journal_lines");
        jdbc.execute("DELETE FROM journal_entries");
        jdbc.execute("DELETE FROM outbox");
        jdbc.execute("DELETE FROM accounts WHERE account_type IN ('CUSTOMER','MERCHANT')");
    }

    private static ScoredTransaction tx(String id, Decision decision, long amountMinor) {
        return ScoredTransaction.newBuilder()
                .setTransactionId(id)
                .setAccountRef("cust-" + id)
                .setMerchantRef("merch-" + id)
                .setEventTimeMillis(Instant.now().minusMillis(120))
                .setAmountMinor(amountMinor)
                .setCurrency("USD")
                .setProductCd("W")
                .setCardFeatures(new HashMap<>())
                .setEmailDomain(null)
                .setDeviceInfo(null)
                .setNumericFeatures(new HashMap<>())
                .setProducerSeq(1L)
                .setLabelIsFraud(null)
                .setRiskScore(decision == Decision.DEGRADED ? null : 0.42)
                .setDecision(decision)
                .setModelVersion("test-model")
                .setScoringLatencyMicros(1000L)
                .setScoredAtMillis(Instant.now())
                .build();
    }

    private LedgerService.Outcome post(ScoredTransaction t) {
        return txTemplate.execute(status -> ledger.post(t));
    }

    private Long count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    private String creditAccountRefFor(String transactionId) {
        return jdbc.queryForObject(
                """
                SELECT a.account_ref
                  FROM journal_lines l
                  JOIN accounts a ON a.id = l.account_id
                  JOIN journal_entries e ON e.id = l.entry_id
                 WHERE e.transaction_id = ? AND l.direction = 'CREDIT'
                """,
                String.class, transactionId);
    }

    @Nested
    @DisplayName("Posting")
    class Posting {

        @Test
        @DisplayName("commits a balanced two-line entry")
        void commitsBalancedEntry() {
            assertThat(post(tx("t1", Decision.APPROVE, 6850)))
                    .isEqualTo(LedgerService.Outcome.COMMITTED);

            assertThat(count("SELECT count(*) FROM journal_entries")).isEqualTo(1);
            assertThat(count("SELECT count(*) FROM journal_lines")).isEqualTo(2);
            assertThat(count("""
                    SELECT count(*) FROM (
                      SELECT entry_id FROM journal_lines GROUP BY entry_id
                      HAVING SUM(amount_minor) FILTER (WHERE direction='DEBIT')
                          <> SUM(amount_minor) FILTER (WHERE direction='CREDIT')) q
                    """)).isZero();
        }

        @Test
        @DisplayName("writes the outbox row in the same transaction as the entry")
        void outboxCommitsWithEntry() {
            post(tx("t2", Decision.APPROVE, 100));
            assertThat(count("SELECT count(*) FROM outbox")).isEqualTo(1);
            assertThat(count("SELECT count(*) FROM outbox WHERE published_at IS NULL")).isEqualTo(1);
        }

        @Test
        @DisplayName("nothing persists when the transaction rolls back")
        void rollbackLeavesNothing() {
            // The dual-write guarantee: entry and outbox row share a fate.
            try {
                txTemplate.execute(status -> {
                    ledger.post(tx("t-rollback", Decision.APPROVE, 500));
                    status.setRollbackOnly();
                    return null;
                });
            } catch (RuntimeException ignored) {
                // rollback-only may surface as an exception depending on config
            }
            assertThat(count("SELECT count(*) FROM journal_entries")).isZero();
            assertThat(count("SELECT count(*) FROM outbox")).isZero();
        }

        @Test
        @DisplayName("records the risk score and model version on the entry")
        void recordsScoreAndModel() {
            post(tx("t3", Decision.REVIEW, 100));
            assertThat(jdbc.queryForObject(
                    "SELECT model_version FROM journal_entries WHERE transaction_id='t3'",
                    String.class)).isEqualTo("test-model");
            assertThat(jdbc.queryForObject(
                    "SELECT risk_score FROM journal_entries WHERE transaction_id='t3'",
                    Double.class)).isEqualTo(0.42);
        }
    }

    @Nested
    @DisplayName("Decision routing")
    class Routing {

        @Test
        @DisplayName("APPROVE credits the merchant")
        void approveCreditsMerchant() {
            post(tx("a1", Decision.APPROVE, 100));
            assertThat(creditAccountRefFor("a1")).isEqualTo("merch-a1");
        }

        @Test
        @DisplayName("DECLINE credits FRAUD_RESERVE, not the merchant")
        void declineCreditsFraudReserve() {
            post(tx("d1", Decision.DECLINE, 100));
            assertThat(creditAccountRefFor("d1")).isEqualTo("SYSTEM_FRAUD_RESERVE");
        }

        @Test
        @DisplayName("REVIEW credits SUSPENSE")
        void reviewCreditsSuspense() {
            post(tx("r1", Decision.REVIEW, 100));
            assertThat(creditAccountRefFor("r1")).isEqualTo("SYSTEM_SUSPENSE");
        }

        @Test
        @DisplayName("DEGRADED still posts, to SUSPENSE, with a null score")
        void degradedStillPosts() {
            // The pipeline never drops a transaction because the model was
            // unavailable. It settles to SUSPENSE and someone reviews it.
            assertThat(post(tx("g1", Decision.DEGRADED, 100)))
                    .isEqualTo(LedgerService.Outcome.COMMITTED);
            assertThat(creditAccountRefFor("g1")).isEqualTo("SYSTEM_SUSPENSE");
            assertThat(jdbc.queryForObject(
                    "SELECT risk_score FROM journal_entries WHERE transaction_id='g1'",
                    Double.class)).isNull();
        }
    }

    @Nested
    @DisplayName("Idempotency")
    class Idempotency {

        @Test
        @DisplayName("a redelivered transaction is suppressed, not double-posted")
        void duplicateSuppressed() {
            // At-least-once delivery guarantees this happens; the constraint is
            // what makes it harmless.
            assertThat(post(tx("dup", Decision.APPROVE, 100)))
                    .isEqualTo(LedgerService.Outcome.COMMITTED);
            assertThat(post(tx("dup", Decision.APPROVE, 100)))
                    .isEqualTo(LedgerService.Outcome.DUPLICATE_SUPPRESSED);

            assertThat(count("SELECT count(*) FROM journal_entries")).isEqualTo(1);
            assertThat(count("SELECT count(*) FROM journal_lines")).isEqualTo(2);
            assertThat(count("SELECT count(*) FROM outbox")).isEqualTo(1);
        }

        @Test
        @DisplayName("suppression is counted so the dashboard shows it")
        void suppressionCounted() {
            post(tx("dup2", Decision.APPROVE, 100));
            double before = registry.get("tip_ledger_duplicates_suppressed_total").counter().count();
            post(tx("dup2", Decision.APPROVE, 100));
            assertThat(registry.get("tip_ledger_duplicates_suppressed_total").counter().count())
                    .isEqualTo(before + 1);
        }

        @Test
        @DisplayName("replaying a whole batch produces no extra postings")
        void batchReplayIsIdempotent() {
            for (int i = 0; i < 20; i++) {
                post(tx("batch-" + i, Decision.APPROVE, 100 + i));
            }
            for (int i = 0; i < 20; i++) {
                post(tx("batch-" + i, Decision.APPROVE, 100 + i));
            }
            assertThat(count("SELECT count(*) FROM journal_entries")).isEqualTo(20);
            assertThat(count("SELECT count(*) FROM journal_lines")).isEqualTo(40);
        }
    }

    @Nested
    @DisplayName("Accounts")
    class Accounts {

        @Test
        @DisplayName("creates derived accounts on first use and reuses them after")
        void accountsAreCreatedOnce() {
            post(tx("acc1", Decision.APPROVE, 100));
            long after1 = count("SELECT count(*) FROM accounts WHERE account_type='CUSTOMER'");

            // Same customer, different transaction.
            ScoredTransaction second = ScoredTransaction.newBuilder(tx("acc2", Decision.APPROVE, 200))
                    .setAccountRef("cust-acc1")
                    .build();
            post(second);

            assertThat(count("SELECT count(*) FROM accounts WHERE account_type='CUSTOMER'"))
                    .as("the same derived account must not be created twice")
                    .isEqualTo(after1);
        }

        @Test
        @DisplayName("system accounts are reused rather than recreated")
        void systemAccountsReused() {
            post(tx("s1", Decision.REVIEW, 100));
            post(tx("s2", Decision.REVIEW, 100));
            assertThat(count("SELECT count(*) FROM accounts WHERE account_type='SUSPENSE'"))
                    .isEqualTo(1);
        }
    }

    @Nested
    @DisplayName("Metrics")
    class Metrics {

        @Test
        @DisplayName("commits and end-to-end latency are recorded")
        void metricsRecorded() {
            MeterRegistry local = new SimpleMeterRegistry();
            LedgerService svc = new LedgerService(jdbc, local);
            txTemplate.execute(s -> svc.post(tx("m1", Decision.APPROVE, 100)));

            assertThat(local.get("tip_ledger_commits_total").counter().count()).isEqualTo(1.0);
            assertThat(local.get("tip_ledger_commit_duration_seconds").timer().count()).isEqualTo(1);
            // eventTimeMillis was set 120ms in the past, so this must have recorded.
            assertThat(local.get("tip_e2e_latency_seconds").timer().count()).isEqualTo(1);
        }
    }
}
