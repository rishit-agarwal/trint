package com.tip.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Verifies the ledger schema against a real PostgreSQL instance.
 *
 * <p>Testcontainers rather than an embedded database, deliberately. The two properties that matter
 * most here — a {@code DEFERRABLE INITIALLY DEFERRED} constraint trigger, and append-only
 * enforcement through role privileges — do not exist in H2 or any in-memory substitute. Testing
 * against a stand-in would let this whole suite pass while the real invariants went unverified,
 * which is worse than having no test at all.
 *
 * <p>These invariants are the ones the service's correctness rests on, so they are asserted here
 * rather than assumed from having read the SQL.
 */
@Testcontainers
class MigrationSchemaTest {

    @Container
    @SuppressWarnings("resource") // closed by the Testcontainers extension
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:16-alpine")
                    .withDatabaseName("tip")
                    .withUsername("tip")
                    .withPassword("tip");

    private static DataSource dataSource;

    @BeforeAll
    static void migrate() {
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setUrl(POSTGRES.getJdbcUrl());
        ds.setUser(POSTGRES.getUsername());
        ds.setPassword(POSTGRES.getPassword());
        dataSource = ds;

        Flyway.configure()
                .dataSource(ds)
                .locations("classpath:db/migration")
                .load()
                .migrate();
    }

    @BeforeEach
    @AfterEach
    void resetLedger() throws SQLException {
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement()) {
            st.execute("DELETE FROM journal_lines");
            st.execute("DELETE FROM journal_entries");
            st.execute("DELETE FROM outbox");
            st.execute("DELETE FROM audit_log");
            st.execute("DELETE FROM accounts WHERE account_type IN ('CUSTOMER','MERCHANT')");
        }
    }

    // ---------------------------------------------------------------- helpers

    private long insertAccount(Connection c, String ref, String type) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO accounts (account_ref, account_type) VALUES (?, ?) RETURNING id")) {
            ps.setString(1, ref);
            ps.setString(2, type);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private long insertEntry(Connection c, String txId, String decision) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO journal_entries (transaction_id, event_time, decision) "
                        + "VALUES (?, now(), ?) RETURNING id")) {
            ps.setString(1, txId);
            ps.setString(2, decision);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private void insertLine(Connection c, long entryId, long accountId, String direction, long amount)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO journal_lines (entry_id, account_id, direction, amount_minor) "
                        + "VALUES (?, ?, ?, ?)")) {
            ps.setLong(1, entryId);
            ps.setLong(2, accountId);
            ps.setString(3, direction);
            ps.setLong(4, amount);
            ps.executeUpdate();
        }
    }

    private long count(String sql) throws SQLException {
        try (Connection c = dataSource.getConnection();
                Statement st = c.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    // ------------------------------------------------------------------ tests

    @Nested
    @DisplayName("Migrations")
    class Migrations {

        @Test
        @DisplayName("create every expected table")
        void tablesExist() throws SQLException {
            for (String table : new String[] {
                "accounts", "journal_entries", "journal_lines",
                "outbox", "processed_messages", "audit_log"
            }) {
                assertThat(count("SELECT count(*) FROM pg_tables WHERE schemaname='public' "
                        + "AND tablename='" + table + "'"))
                        .as("table %s", table)
                        .isEqualTo(1);
            }
        }

        @Test
        @DisplayName("seed the singleton system accounts")
        void systemAccountsSeeded() throws SQLException {
            assertThat(count("SELECT count(*) FROM accounts WHERE account_type='SUSPENSE'"))
                    .isEqualTo(1);
            assertThat(count("SELECT count(*) FROM accounts WHERE account_type='FRAUD_RESERVE'"))
                    .isEqualTo(1);
        }

        @Test
        @DisplayName("are idempotent -- re-running Flyway is a no-op")
        void rerunIsClean() {
            assertThatCode(() -> Flyway.configure()
                    .dataSource(dataSource)
                    .locations("classpath:db/migration")
                    .load()
                    .migrate())
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("index unpublished outbox rows partially, not the whole table")
        void outboxPartialIndexExists() throws SQLException {
            // A full index on published_at would grow without bound while the
            // relay only ever queries the NULL slice.
            assertThat(count("SELECT count(*) FROM pg_indexes WHERE tablename='outbox' "
                    + "AND indexdef LIKE '%published_at IS NULL%'"))
                    .isEqualTo(1);
        }
    }

    @Nested
    @DisplayName("Double-entry invariant")
    class DoubleEntry {

        @Test
        @DisplayName("a balanced two-line entry commits")
        void balancedCommits() throws SQLException {
            try (Connection c = dataSource.getConnection()) {
                c.setAutoCommit(false);
                long cust = insertAccount(c, "cust-1", "CUSTOMER");
                long merch = insertAccount(c, "merch-1", "MERCHANT");
                long entry = insertEntry(c, "tx-balanced", "APPROVE");
                insertLine(c, entry, cust, "DEBIT", 6850);
                insertLine(c, entry, merch, "CREDIT", 6850);
                c.commit();
            }
            assertThat(count("SELECT count(*) FROM journal_entries")).isEqualTo(1);
            assertThat(count("SELECT count(*) FROM journal_lines")).isEqualTo(2);
        }

        @Test
        @DisplayName("the trigger is DEFERRED, so a mid-transaction imbalance is allowed")
        void deferredAllowsTransientImbalance() throws SQLException {
            // This is the whole point of DEFERRABLE INITIALLY DEFERRED. After the
            // debit line and before the credit, debits=6850 and credits=0. An
            // immediate trigger would fire there and reject every correct
            // two-line entry ever written.
            try (Connection c = dataSource.getConnection()) {
                c.setAutoCommit(false);
                long cust = insertAccount(c, "cust-2", "CUSTOMER");
                long merch = insertAccount(c, "merch-2", "MERCHANT");
                long entry = insertEntry(c, "tx-transient", "APPROVE");

                assertThatCode(() -> insertLine(c, entry, cust, "DEBIT", 6850))
                        .as("inserting only the debit must NOT raise")
                        .doesNotThrowAnyException();

                insertLine(c, entry, merch, "CREDIT", 6850);
                c.commit();
            }
            assertThat(count("SELECT count(*) FROM journal_entries")).isEqualTo(1);
        }

        @Test
        @DisplayName("an unbalanced entry aborts at COMMIT and leaves nothing behind")
        void unbalancedAborts() throws SQLException {
            try (Connection c = dataSource.getConnection()) {
                c.setAutoCommit(false);
                long cust = insertAccount(c, "cust-3", "CUSTOMER");
                long merch = insertAccount(c, "merch-3", "MERCHANT");
                long entry = insertEntry(c, "tx-unbalanced", "APPROVE");
                insertLine(c, entry, cust, "DEBIT", 5000);
                insertLine(c, entry, merch, "CREDIT", 4999);

                // The violation surfaces from COMMIT, not from INSERT. Service
                // code has to handle it there.
                assertThatThrownBy(c::commit)
                        .isInstanceOf(SQLException.class)
                        .hasMessageContaining("Unbalanced journal entry");
                c.rollback();
            }
            // A half-posted entry must never be visible.
            assertThat(count("SELECT count(*) FROM journal_entries")).isZero();
            assertThat(count("SELECT count(*) FROM journal_lines")).isZero();
        }

        @Test
        @DisplayName("a single-sided entry aborts")
        void singleSidedAborts() throws SQLException {
            try (Connection c = dataSource.getConnection()) {
                c.setAutoCommit(false);
                long cust = insertAccount(c, "cust-4", "CUSTOMER");
                long entry = insertEntry(c, "tx-one-sided", "APPROVE");
                insertLine(c, entry, cust, "DEBIT", 100);
                assertThatThrownBy(c::commit).isInstanceOf(SQLException.class);
                c.rollback();
            }
            assertThat(count("SELECT count(*) FROM journal_entries")).isZero();
        }

        @Test
        @DisplayName("a multi-line entry balances in aggregate, not pairwise")
        void multiLineBalances() throws SQLException {
            try (Connection c = dataSource.getConnection()) {
                c.setAutoCommit(false);
                long cust = insertAccount(c, "cust-5", "CUSTOMER");
                long merch = insertAccount(c, "merch-5", "MERCHANT");
                long fee = insertAccount(c, "fee-5", "MERCHANT");
                long entry = insertEntry(c, "tx-split", "APPROVE");
                insertLine(c, entry, cust, "DEBIT", 10_000);
                insertLine(c, entry, merch, "CREDIT", 9_700);
                insertLine(c, entry, fee, "CREDIT", 300);
                c.commit();
            }
            assertThat(count("SELECT count(*) FROM journal_lines")).isEqualTo(3);
        }

        @Test
        @DisplayName("zero and negative amounts are rejected")
        void nonPositiveAmountsRejected() throws SQLException {
            try (Connection c = dataSource.getConnection()) {
                c.setAutoCommit(false);
                long cust = insertAccount(c, "cust-6", "CUSTOMER");
                long entry = insertEntry(c, "tx-zero", "APPROVE");
                assertThatThrownBy(() -> insertLine(c, entry, cust, "DEBIT", 0))
                        .isInstanceOf(SQLException.class);
                c.rollback();
            }
            try (Connection c = dataSource.getConnection()) {
                c.setAutoCommit(false);
                long cust = insertAccount(c, "cust-7", "CUSTOMER");
                long entry = insertEntry(c, "tx-neg", "APPROVE");
                assertThatThrownBy(() -> insertLine(c, entry, cust, "DEBIT", -100))
                        .isInstanceOf(SQLException.class);
                c.rollback();
            }
        }

        @Test
        @DisplayName("an invalid direction is rejected")
        void invalidDirectionRejected() throws SQLException {
            try (Connection c = dataSource.getConnection()) {
                c.setAutoCommit(false);
                long cust = insertAccount(c, "cust-8", "CUSTOMER");
                long entry = insertEntry(c, "tx-dir", "APPROVE");
                assertThatThrownBy(() -> insertLine(c, entry, cust, "SIDEWAYS", 100))
                        .isInstanceOf(SQLException.class);
                c.rollback();
            }
        }
    }

    @Nested
    @DisplayName("Idempotency")
    class Idempotency {

        @Test
        @DisplayName("a duplicate transaction_id is rejected by the unique constraint")
        void duplicateRejected() throws SQLException {
            try (Connection c = dataSource.getConnection()) {
                c.setAutoCommit(false);
                long cust = insertAccount(c, "cust-9", "CUSTOMER");
                long merch = insertAccount(c, "merch-9", "MERCHANT");
                long entry = insertEntry(c, "tx-dup", "APPROVE");
                insertLine(c, entry, cust, "DEBIT", 500);
                insertLine(c, entry, merch, "CREDIT", 500);
                c.commit();
            }

            // The redelivery. This is what makes at-least-once delivery safe:
            // correctness does not depend on the service checking first.
            try (Connection c = dataSource.getConnection()) {
                assertThatThrownBy(() -> insertEntry(c, "tx-dup", "APPROVE"))
                        .isInstanceOf(SQLException.class)
                        .hasMessageContaining("journal_entries_transaction_id_key");
            }
            assertThat(count("SELECT count(*) FROM journal_entries")).isEqualTo(1);
            assertThat(count("SELECT count(*) FROM journal_lines")).isEqualTo(2);
        }

        @Test
        @DisplayName("processed_messages dedupes on (topic, partition, offset)")
        void processedMessagesDedupe() throws SQLException {
            try (Connection c = dataSource.getConnection();
                    Statement st = c.createStatement()) {
                st.execute("INSERT INTO processed_messages (topic, partition, offset_val) "
                        + "VALUES ('ledger.events', 0, 42)");
                assertThatThrownBy(() -> st.execute(
                        "INSERT INTO processed_messages (topic, partition, offset_val) "
                                + "VALUES ('ledger.events', 0, 42)"))
                        .isInstanceOf(SQLException.class);
                // Same offset on a different partition is a different record.
                assertThatCode(() -> st.execute(
                        "INSERT INTO processed_messages (topic, partition, offset_val) "
                                + "VALUES ('ledger.events', 1, 42)"))
                        .doesNotThrowAnyException();
            }
        }
    }

    @Nested
    @DisplayName("Outbox")
    class Outbox {

        @Test
        @DisplayName("commits atomically with the journal entry")
        void outboxIsTransactional() throws SQLException {
            // The dual-write gap: if these could commit separately, a crash
            // between them loses the event while the money has already moved.
            try (Connection c = dataSource.getConnection()) {
                c.setAutoCommit(false);
                long cust = insertAccount(c, "cust-10", "CUSTOMER");
                long merch = insertAccount(c, "merch-10", "MERCHANT");
                long entry = insertEntry(c, "tx-outbox", "APPROVE");
                insertLine(c, entry, cust, "DEBIT", 250);
                insertLine(c, entry, merch, "CREDIT", 250);
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO outbox (aggregate_type, aggregate_id, event_type, payload) "
                                + "VALUES ('LEDGER_ENTRY', ?, 'LedgerEvent', ?)")) {
                    ps.setString(1, String.valueOf(entry));
                    ps.setBytes(2, new byte[] {1, 2, 3});
                    ps.executeUpdate();
                }
                c.rollback(); // simulate the crash
            }
            assertThat(count("SELECT count(*) FROM journal_entries")).isZero();
            assertThat(count("SELECT count(*) FROM outbox"))
                    .as("outbox row must roll back with the entry, never survive alone")
                    .isZero();
        }

        @Test
        @DisplayName("rows start unpublished and are visible to the relay query")
        void unpublishedRowsAreSelectable() throws SQLException {
            try (Connection c = dataSource.getConnection();
                    PreparedStatement ps = c.prepareStatement(
                            "INSERT INTO outbox (aggregate_type, aggregate_id, event_type, payload) "
                                    + "VALUES ('LEDGER_ENTRY', '1', 'LedgerEvent', ?)")) {
                ps.setBytes(1, new byte[] {9});
                ps.executeUpdate();
            }
            assertThat(count("SELECT count(*) FROM outbox WHERE published_at IS NULL")).isEqualTo(1);

            // The relay's actual query shape.
            try (Connection c = dataSource.getConnection();
                    Statement st = c.createStatement();
                    ResultSet rs = st.executeQuery(
                            "SELECT id FROM outbox WHERE published_at IS NULL "
                                    + "ORDER BY id LIMIT 500 FOR UPDATE SKIP LOCKED")) {
                assertThat(rs.next()).isTrue();
            }
        }
    }

    @Nested
    @DisplayName("Append-only audit log")
    class AppendOnly {

        private static final String AUDIT_USER = "audit_test_user";

        @BeforeEach
        void createAuditUser() throws SQLException {
            try (Connection c = dataSource.getConnection(); Statement st = c.createStatement()) {
                st.execute("DROP USER IF EXISTS " + AUDIT_USER);
                st.execute("CREATE USER " + AUDIT_USER + " WITH PASSWORD 'test'");
                st.execute("GRANT audit_role TO " + AUDIT_USER);
            }
        }

        private Connection asAuditRole() throws SQLException {
            Connection c = dataSource.getConnection();
            try (Statement st = c.createStatement()) {
                st.execute("SET ROLE " + AUDIT_USER);
            }
            return c;
        }

        @Test
        @DisplayName("permits INSERT but denies UPDATE, DELETE and TRUNCATE")
        void auditLogIsAppendOnly() throws SQLException {
            try (Connection c = asAuditRole(); Statement st = c.createStatement()) {
                assertThatCode(() -> st.execute(
                        "INSERT INTO audit_log (event_id, event_type, payload) "
                                + "VALUES ('e1', 'LEDGER_COMMIT', '{}'::jsonb)"))
                        .doesNotThrowAnyException();

                assertThatThrownBy(() -> st.execute(
                        "UPDATE audit_log SET payload='{\"x\":1}'::jsonb WHERE event_id='e1'"))
                        .isInstanceOf(SQLException.class)
                        .hasMessageContaining("permission denied");

                assertThatThrownBy(() -> st.execute("DELETE FROM audit_log WHERE event_id='e1'"))
                        .isInstanceOf(SQLException.class)
                        .hasMessageContaining("permission denied");

                assertThatThrownBy(() -> st.execute("TRUNCATE audit_log"))
                        .isInstanceOf(SQLException.class)
                        .hasMessageContaining("permission denied");
            }
        }

        @Test
        @DisplayName("can read the ledger for reconciliation but never write to it")
        void auditCannotWriteTheLedger() throws SQLException {
            try (Connection c = asAuditRole(); Statement st = c.createStatement()) {
                assertThatCode(() -> st.executeQuery("SELECT count(*) FROM journal_entries"))
                        .as("reconciliation needs read access")
                        .doesNotThrowAnyException();

                assertThatThrownBy(() -> st.execute(
                        "INSERT INTO journal_entries (transaction_id, event_time, decision) "
                                + "VALUES ('tx-by-audit', now(), 'APPROVE')"))
                        .isInstanceOf(SQLException.class)
                        .hasMessageContaining("permission denied");
            }
        }

        @Test
        @DisplayName("duplicate event_id is rejected, so redelivery cannot double-append")
        void duplicateEventIdRejected() throws SQLException {
            try (Connection c = asAuditRole(); Statement st = c.createStatement()) {
                st.execute("INSERT INTO audit_log (event_id, event_type, payload) "
                        + "VALUES ('e-dup', 'LEDGER_COMMIT', '{}'::jsonb)");
                assertThatThrownBy(() -> st.execute(
                        "INSERT INTO audit_log (event_id, event_type, payload) "
                                + "VALUES ('e-dup', 'LEDGER_COMMIT', '{}'::jsonb)"))
                        .isInstanceOf(SQLException.class);
            }
        }
    }

    @Nested
    @DisplayName("Standing assertions (AC-05)")
    class StandingAssertions {

        @Test
        @DisplayName("every entry balances and carries exactly two lines")
        void ledgerIsConsistent() throws SQLException {
            try (Connection c = dataSource.getConnection()) {
                c.setAutoCommit(false);
                long cust = insertAccount(c, "cust-11", "CUSTOMER");
                long merch = insertAccount(c, "merch-11", "MERCHANT");
                for (int i = 0; i < 25; i++) {
                    long entry = insertEntry(c, "tx-bulk-" + i, "APPROVE");
                    insertLine(c, entry, cust, "DEBIT", 100 + i);
                    insertLine(c, entry, merch, "CREDIT", 100 + i);
                }
                c.commit();
            }

            assertThat(count("SELECT count(*) FROM (SELECT entry_id FROM journal_lines "
                    + "GROUP BY entry_id HAVING "
                    + "SUM(amount_minor) FILTER (WHERE direction='DEBIT') <> "
                    + "SUM(amount_minor) FILTER (WHERE direction='CREDIT')) q"))
                    .as("unbalanced entries")
                    .isZero();

            assertThat(count("SELECT count(*) FROM journal_lines"))
                    .isEqualTo(2 * count("SELECT count(*) FROM journal_entries"));
        }
    }
}
