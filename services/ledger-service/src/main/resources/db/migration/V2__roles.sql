-- ============================================================================
-- V2: Least-privilege database roles.
--
-- The point of this migration is that `audit_log` being append-only is a
-- PROPERTY OF THE DATABASE, not a promise made by application code. A service
-- that holds no UPDATE grant cannot update, whether through a bug, a careless
-- migration, a debugging session, or an operator under pressure at 3am.
--
-- This is cheap to set up and it is the difference between "we intend not to
-- rewrite history" and "we cannot rewrite history".
--
-- Note on Flyway: this runs as the migration user, which owns the objects, so
-- it retains full rights regardless of what is granted below. The restricted
-- roles are for the services at runtime.
-- ============================================================================


-- ----------------------------------------------------------------------------
-- Roles.
--
-- NOLOGIN group roles: the actual login users granted these are created by the
-- container's init, so credentials never live in a committed migration.
-- IF NOT EXISTS is not available for roles before PG 16 in all forms, so guard
-- with a DO block to keep the migration idempotent on re-runs.
-- ----------------------------------------------------------------------------
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'ledger_role') THEN
        CREATE ROLE ledger_role NOLOGIN;
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'audit_role') THEN
        CREATE ROLE audit_role NOLOGIN;
    END IF;
END $$;

COMMENT ON ROLE ledger_role IS 'Runtime role for ledger-service: writes journal entries and the outbox.';
COMMENT ON ROLE audit_role  IS 'Runtime role for audit-service: appends to audit_log, and cannot rewrite it.';


-- ----------------------------------------------------------------------------
-- ledger_role -- writes the ledger and drives the outbox relay.
--
-- No DELETE anywhere. Journal history is immutable. The relay needs UPDATE on
-- outbox only to stamp published_at; it has no reason to modify anything else,
-- so it is granted on that single column.
-- ----------------------------------------------------------------------------
GRANT USAGE ON SCHEMA public TO ledger_role;

GRANT SELECT, INSERT ON accounts, journal_entries, journal_lines TO ledger_role;
GRANT SELECT, INSERT ON outbox TO ledger_role;
GRANT UPDATE (published_at) ON outbox TO ledger_role;

GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO ledger_role;


-- ----------------------------------------------------------------------------
-- audit_role -- appends to the audit log, and provably cannot rewrite it.
--
-- The REVOKE lines below are the load-bearing ones. They are redundant with
-- "we simply never granted UPDATE or DELETE", and that redundancy is
-- deliberate: it makes the intent explicit to anyone reading the schema, and it
-- survives someone later adding a broad GRANT ALL in a hurry.
-- ----------------------------------------------------------------------------
GRANT USAGE ON SCHEMA public TO audit_role;

GRANT SELECT, INSERT ON audit_log TO audit_role;
GRANT SELECT, INSERT ON processed_messages TO audit_role;

-- Reconciliation reads the ledger; it must never write to it.
GRANT SELECT ON accounts, journal_entries, journal_lines TO audit_role;

GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO audit_role;

-- The append-only guarantee, stated as a prohibition.
REVOKE UPDATE, DELETE, TRUNCATE ON audit_log FROM audit_role;
REVOKE UPDATE, DELETE, TRUNCATE ON journal_entries, journal_lines, accounts FROM audit_role;

-- Dedupe bookkeeping is insert-only too: a processed message never becomes
-- unprocessed.
REVOKE UPDATE, DELETE, TRUNCATE ON processed_messages FROM audit_role;


-- ----------------------------------------------------------------------------
-- Default privileges for anything added by later migrations.
--
-- Without this, a table created in V3 would be invisible to the service roles
-- until someone remembered to grant it -- and that omission shows up as a
-- runtime permission error in production, not a failing test.
-- ----------------------------------------------------------------------------
ALTER DEFAULT PRIVILEGES IN SCHEMA public
    GRANT SELECT, INSERT ON TABLES TO ledger_role;
ALTER DEFAULT PRIVILEGES IN SCHEMA public
    GRANT USAGE, SELECT ON SEQUENCES TO ledger_role;

ALTER DEFAULT PRIVILEGES IN SCHEMA public
    GRANT SELECT ON TABLES TO audit_role;
ALTER DEFAULT PRIVILEGES IN SCHEMA public
    GRANT USAGE, SELECT ON SEQUENCES TO audit_role;
