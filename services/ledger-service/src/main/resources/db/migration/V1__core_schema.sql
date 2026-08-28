-- ============================================================================
-- V1: Core ledger schema.
--
-- ledger-service owns every table in this database, including the ones
-- audit-service writes to. One schema owner keeps migrations linear and avoids
-- two services racing to define the same objects at boot.
--
-- The design goal throughout: make incorrect states impossible to represent,
-- and enforce that in the DATABASE rather than in application code. Application
-- checks are bypassed by the next caller who forgets them; a constraint is not.
-- ============================================================================


-- ----------------------------------------------------------------------------
-- accounts
--
-- IEEE-CIS has no account or balance concept -- it has cards, addresses and
-- amounts. So each transaction is modelled as a settlement between a derived
-- customer account and a derived merchant account:
--
--     account_ref  = sha256(card1 || card2 || addr1)[0:16]
--     merchant_ref = sha256(ProductCD || R_emaildomain)[0:16]
--
-- SUSPENSE and FRAUD_RESERVE are singleton system accounts, the counterparty
-- for outcomes that are not a completed settlement. This is a deliberate
-- modelling decision, stated rather than hidden: anyone who knows payments will
-- ask where the balances came from, and "the dataset has none, so I modelled a
-- two-sided settlement with suspense accounts for non-approved outcomes" is a
-- better answer than pretending the gap is not there.
-- ----------------------------------------------------------------------------
CREATE TABLE accounts (
    id           BIGSERIAL PRIMARY KEY,
    account_ref  TEXT        NOT NULL UNIQUE,
    account_type TEXT        NOT NULL
                 CHECK (account_type IN ('CUSTOMER', 'MERCHANT', 'SUSPENSE', 'FRAUD_RESERVE')),
    currency     CHAR(3)     NOT NULL DEFAULT 'USD',
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);

COMMENT ON TABLE accounts IS
    'Derived pseudo-accounts. IEEE-CIS has no account concept; refs are stable hashes of card/address fields.';
COMMENT ON COLUMN accounts.account_ref IS
    'Stable 16-char hash. Also the Kafka partition key, so all events for one account preserve order.';


-- ----------------------------------------------------------------------------
-- journal_entries
--
-- One row per transaction. `transaction_id UNIQUE` is the idempotency key and
-- the single most important constraint in the schema.
--
-- The outbox relay delivers at-least-once by construction, and Kafka consumers
-- can be re-delivered after a crash between processing and offset commit. So a
-- duplicate WILL arrive; the only question is whether it double-posts. Here it
-- cannot: the second insert violates this constraint, the service catches it,
-- counts it as a suppressed duplicate, and acks. Correctness does not depend on
-- the service remembering to check first.
-- ----------------------------------------------------------------------------
CREATE TABLE journal_entries (
    id             BIGSERIAL PRIMARY KEY,
    transaction_id TEXT             NOT NULL UNIQUE,
    event_time     TIMESTAMPTZ      NOT NULL,
    risk_score     DOUBLE PRECISION,
    decision       TEXT             NOT NULL
                   CHECK (decision IN ('APPROVE', 'REVIEW', 'DECLINE', 'DEGRADED')),
    model_version  TEXT,
    committed_at   TIMESTAMPTZ      NOT NULL DEFAULT now()
);

COMMENT ON COLUMN journal_entries.transaction_id IS
    'Idempotency key. A redelivered message hits this constraint and is suppressed, not double-posted.';
COMMENT ON COLUMN journal_entries.risk_score IS
    'NULL when decision = DEGRADED: the model was unavailable but the transaction was still settled.';

CREATE INDEX idx_journal_entries_committed_at ON journal_entries (committed_at);
CREATE INDEX idx_journal_entries_decision ON journal_entries (decision);


-- ----------------------------------------------------------------------------
-- journal_lines
--
-- The double-entry postings. Every entry has exactly two lines here, and their
-- debits and credits must sum equal -- enforced below by a deferred trigger.
--
-- amount_minor is BIGINT (cents), never a float. Money in floating point
-- accumulates representation error, and a ledger that does not balance to the
-- cent is not a ledger.
--
-- ON DELETE RESTRICT on the entry FK: journal lines are immutable history.
-- Deleting an entry out from under its lines should be impossible, not merely
-- discouraged.
-- ----------------------------------------------------------------------------
CREATE TABLE journal_lines (
    id           BIGSERIAL PRIMARY KEY,
    entry_id     BIGINT NOT NULL REFERENCES journal_entries (id) ON DELETE RESTRICT,
    account_id   BIGINT NOT NULL REFERENCES accounts (id),
    direction    TEXT   NOT NULL CHECK (direction IN ('DEBIT', 'CREDIT')),
    amount_minor BIGINT NOT NULL CHECK (amount_minor > 0)
);

COMMENT ON COLUMN journal_lines.amount_minor IS
    'Minor units (cents) as an integer. Never a float: money in binary floating point does not balance.';

CREATE INDEX idx_journal_lines_entry_id ON journal_lines (entry_id);
CREATE INDEX idx_journal_lines_account_id ON journal_lines (account_id);


-- ----------------------------------------------------------------------------
-- The double-entry invariant, enforced by the database.
--
-- The DEFERRABLE INITIALLY DEFERRED part is the whole trick, and it is worth
-- understanding rather than copying.
--
-- A balanced entry is only balanced once ALL of its lines exist. Insert the
-- debit line and, at that instant, debits=100 and credits=0 -- unbalanced. An
-- ordinary AFTER INSERT trigger fires immediately and would reject every
-- two-line entry ever written, including correct ones.
--
-- DEFERRABLE INITIALLY DEFERRED moves the check to COMMIT time, after every
-- line of the transaction is in place. A balanced pair passes; an unbalanced
-- entry aborts the whole transaction. Which is exactly right: a half-posted
-- entry must never be visible, and "abort" is the only safe outcome.
--
-- Note this also means a violation surfaces at commit, not at insert -- the
-- application must handle the exception from the COMMIT call, not just from the
-- INSERT.
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION assert_balanced_entry() RETURNS TRIGGER AS $$
DECLARE
    debits  BIGINT;
    credits BIGINT;
BEGIN
    SELECT COALESCE(SUM(amount_minor) FILTER (WHERE direction = 'DEBIT'), 0),
           COALESCE(SUM(amount_minor) FILTER (WHERE direction = 'CREDIT'), 0)
      INTO debits, credits
      FROM journal_lines
     WHERE entry_id = NEW.entry_id;

    IF debits <> credits THEN
        RAISE EXCEPTION
            'Unbalanced journal entry %: debits=% credits=% (difference %)',
            NEW.entry_id, debits, credits, debits - credits
            USING ERRCODE = 'check_violation';
    END IF;

    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

COMMENT ON FUNCTION assert_balanced_entry() IS
    'Fires at COMMIT (deferred), when all lines of an entry exist. An immediate trigger would reject every correct two-line entry.';

CREATE CONSTRAINT TRIGGER trg_balanced_entry
    AFTER INSERT ON journal_lines
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW
    EXECUTE FUNCTION assert_balanced_entry();


-- ----------------------------------------------------------------------------
-- outbox  -- the transactional outbox pattern
--
-- This table closes the dual-write gap. Without it, ledger-service would have
-- to write the journal entry to Postgres and publish to Kafka as two separate
-- operations, and a crash between them loses the event with no trace: the money
-- moved but nothing downstream knows.
--
-- Instead the outbox row is written in the SAME database transaction as the
-- journal entry. Either both commit or neither does. A separate relay then
-- polls this table and publishes. The relay can crash, double-publish, or lag;
-- none of that can lose an event, because the event is already durable here.
--
-- Delivery is therefore at-least-once, which makes downstream idempotency
-- mandatory rather than optional -- see processed_messages.
--
-- The partial index matters: it covers only unpublished rows, so it stays small
-- and fast no matter how large the table grows. A full index on published_at
-- would grow without bound while the relay only ever queries the NULL slice.
-- ----------------------------------------------------------------------------
CREATE TABLE outbox (
    id             BIGSERIAL PRIMARY KEY,
    aggregate_type TEXT        NOT NULL,
    aggregate_id   TEXT        NOT NULL,
    event_type     TEXT        NOT NULL,
    payload        BYTEA       NOT NULL,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    published_at   TIMESTAMPTZ
);

COMMENT ON TABLE outbox IS
    'Transactional outbox. Written in the same DB transaction as the journal entry, so a crash cannot lose the event.';
COMMENT ON COLUMN outbox.payload IS
    'Avro-encoded LedgerEvent.';

CREATE INDEX idx_outbox_unpublished
    ON outbox (id)
    WHERE published_at IS NULL;


-- ----------------------------------------------------------------------------
-- processed_messages  -- consumer-side dedupe
--
-- Because outbox delivery is at-least-once, audit-service will see the same
-- event more than once. Keying on (topic, partition, offset) is exact: that
-- triple uniquely identifies a Kafka record, so a redelivery is recognised
-- without needing to inspect or trust the payload.
-- ----------------------------------------------------------------------------
CREATE TABLE processed_messages (
    topic        TEXT        NOT NULL,
    partition    INT         NOT NULL,
    offset_val   BIGINT      NOT NULL,
    processed_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (topic, partition, offset_val)
);

COMMENT ON TABLE processed_messages IS
    'Dedupe key for at-least-once delivery. (topic, partition, offset) uniquely identifies a Kafka record.';


-- ----------------------------------------------------------------------------
-- audit_log  -- append-only
--
-- "Append-only" is enforced by revoking UPDATE and DELETE from the role that
-- writes here (see V2), not by convention or code review. A permission the role
-- does not hold cannot be exercised by a bug, a migration, or an operator in a
-- hurry.
-- ----------------------------------------------------------------------------
CREATE TABLE audit_log (
    id          BIGSERIAL PRIMARY KEY,
    event_id    TEXT        NOT NULL UNIQUE,
    event_type  TEXT        NOT NULL,
    payload     JSONB       NOT NULL,
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

COMMENT ON TABLE audit_log IS
    'Append-only. UPDATE and DELETE are revoked from audit_role at the database level, not merely by convention.';

CREATE INDEX idx_audit_log_event_type ON audit_log (event_type);
CREATE INDEX idx_audit_log_recorded_at ON audit_log (recorded_at);


-- ----------------------------------------------------------------------------
-- System accounts.
--
-- Seeded here rather than created lazily by the application: they are part of
-- the schema's contract, and a ledger that invents its own suspense account at
-- runtime has a race condition waiting to happen.
-- ----------------------------------------------------------------------------
INSERT INTO accounts (account_ref, account_type, currency) VALUES
    ('SYSTEM_SUSPENSE',      'SUSPENSE',      'USD'),
    ('SYSTEM_FRAUD_RESERVE', 'FRAUD_RESERVE', 'USD');
