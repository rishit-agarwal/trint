# Database design

Postgres 16 owns the ledger, the outbox, and the audit log. `ledger-service` owns every
migration, including the tables `audit-service` writes to — one schema owner keeps migrations
linear and avoids two services racing to define the same objects at boot.

The design goal throughout: **make incorrect states impossible to represent, and enforce that in
the database rather than in application code.** An application check is bypassed by the next
caller who forgets it. A constraint is not.

Migrations live in [`services/ledger-service/src/main/resources/db/migration/`](../services/ledger-service/src/main/resources/db/migration/).

---

## Schema

```mermaid
erDiagram
    accounts ||--o{ journal_lines : "posted against"
    journal_entries ||--|{ journal_lines : "has exactly 2"

    accounts {
        bigserial id PK
        text account_ref UK "sha256 hash, also the Kafka partition key"
        text account_type "CUSTOMER|MERCHANT|SUSPENSE|FRAUD_RESERVE"
        char currency
    }
    journal_entries {
        bigserial id PK
        text transaction_id UK "IDEMPOTENCY KEY"
        timestamptz event_time
        float risk_score "NULL when DEGRADED"
        text decision "APPROVE|REVIEW|DECLINE|DEGRADED"
        text model_version
    }
    journal_lines {
        bigserial id PK
        bigint entry_id FK
        bigint account_id FK
        text direction "DEBIT|CREDIT"
        bigint amount_minor "cents, never a float"
    }
    outbox {
        bigserial id PK
        text aggregate_id
        bytea payload "Avro-encoded LedgerEvent"
        timestamptz published_at "NULL until relayed"
    }
    processed_messages {
        text topic PK
        int partition PK
        bigint offset_val PK
    }
    audit_log {
        bigserial id PK
        text event_id UK
        jsonb payload
    }
```

---

## The five load-bearing decisions

### 1. The deferred constraint trigger

This is the detail most worth understanding rather than copying.

A journal entry is only balanced once **all** its lines exist. Insert the debit line and, at that
instant, debits = 6850 and credits = 0 — unbalanced. An ordinary `AFTER INSERT` trigger fires
immediately and would reject every two-line entry ever written, **including correct ones**.

`DEFERRABLE INITIALLY DEFERRED` moves the check to `COMMIT`, after every line is in place:

```sql
CREATE CONSTRAINT TRIGGER trg_balanced_entry
    AFTER INSERT ON journal_lines
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW
    EXECUTE FUNCTION assert_balanced_entry();
```

A consequence worth planning for: **a violation surfaces at commit, not at insert.** The
application must handle the exception thrown from `COMMIT`, not just from the `INSERT`.

### 2. `transaction_id UNIQUE` is the idempotency key

The outbox relay delivers at-least-once by construction, and a Kafka consumer can be re-delivered
a message after crashing between processing and offset commit. A duplicate **will** arrive; the
only question is whether it double-posts.

Here it cannot. The second insert violates the unique constraint, the service catches it, counts
it as `tip_ledger_duplicates_suppressed_total`, and acks. Correctness does not depend on the
service remembering to check first.

### 3. Money is `BIGINT`, never a float

`amount_minor` holds cents as an integer. Binary floating point cannot represent `0.10` exactly,
and a ledger that does not balance to the cent is not a ledger.

### 4. Append-only is a privilege, not a promise

`audit_log` being append-only is enforced by revoking `UPDATE`, `DELETE` and `TRUNCATE` from
`audit_role` — not by convention or code review. A permission the role does not hold cannot be
exercised by a bug, a careless migration, a debugging session, or an operator under pressure.

`audit_role` can read the ledger (reconciliation needs it) but never write to it.

### 5. The outbox closes the dual-write gap

Without it, `ledger-service` would write to Postgres and publish to Kafka as two separate
operations — and a crash between them loses the event silently: the money moved, but nothing
downstream knows.

Instead the outbox row is written in the **same database transaction** as the journal entry.
Either both commit or neither does. A separate relay polls and publishes. The relay can crash,
double-publish, or lag; none of that loses an event, because the event is already durable.

The partial index matters:

```sql
CREATE INDEX idx_outbox_unpublished ON outbox (id) WHERE published_at IS NULL;
```

It covers only unpublished rows, so it stays small no matter how large the table grows. A full
index on `published_at` would grow without bound while the relay only ever queries the `NULL`
slice.

---

## Account derivation

IEEE-CIS has no account or balance concept — it has cards, addresses and amounts. Each
transaction is modelled as a settlement between a derived customer account and a derived merchant
account:

```
account_ref  = sha256(card1 || card2 || addr1)[0:16]
merchant_ref = sha256(ProductCD || R_emaildomain)[0:16]
```

| Decision | Debit | Credit |
|---|---|---|
| `APPROVE` | customer | merchant |
| `DECLINE` | customer | `FRAUD_RESERVE` |
| `REVIEW` | customer | `SUSPENSE` |
| `DEGRADED` | customer | `SUSPENSE` |

`SUSPENSE` and `FRAUD_RESERVE` are singleton system accounts, seeded in `V1` rather than created
lazily — a ledger that invents its own suspense account at runtime has a race condition waiting
to happen.

This is a deliberate modelling decision, stated rather than hidden. Anyone who knows payments will
ask where the balances came from, and *"the dataset has none, so I modelled a two-sided settlement
with suspense accounts for non-approved outcomes"* is a better answer than pretending the gap
isn't there.

---

## Verification — actually run, 2026-08-28

Against Postgres 16 in the compose stack, with `V1` and `V2` applied.

### Double-entry invariant

| Test | Expected | Result |
|---|---|---|
| Balanced two-line entry (6850 DR / 6850 CR) | commits | ✅ `COMMIT` |
| Unbalanced entry (5000 DR / 4999 CR) | aborts at COMMIT | ✅ see below |
| Duplicate `transaction_id` | rejected | ✅ see below |

```
ERROR:  Unbalanced journal entry 2: debits=5000 credits=4999 (difference 1)
CONTEXT:  PL/pgSQL function assert_balanced_entry() line 13 at RAISE

ERROR:  duplicate key value violates unique constraint "journal_entries_transaction_id_key"
DETAIL:  Key (transaction_id)=(tx-balanced) already exists.
```

After all three, exactly **1 entry and 2 lines** persisted — the aborted transaction left nothing
behind, which is the property that matters. A half-posted entry must never be visible.

### Append-only enforcement

Acting as a login user granted `audit_role`:

| Operation | Expected | Result |
|---|---|---|
| `INSERT INTO audit_log` | succeed | ✅ `INSERT 0 1` |
| `UPDATE audit_log` | denied | ✅ `permission denied for table audit_log` |
| `DELETE FROM audit_log` | denied | ✅ `permission denied for table audit_log` |
| `TRUNCATE audit_log` | denied | ✅ `permission denied for table audit_log` |
| `INSERT INTO journal_entries` | denied | ✅ `permission denied for table journal_entries` |
| `SELECT FROM journal_entries` | succeed | ✅ reconciliation can read the ledger |

The pre-existing `audit_log` row was verified unmodified afterwards.

### Reproducing

```bash
docker compose -f infra/docker-compose.yml --env-file .env up -d
docker exec -i tip-postgres psql -U tip -d tip < services/ledger-service/src/main/resources/db/migration/V1__core_schema.sql
docker exec -i tip-postgres psql -U tip -d tip < services/ledger-service/src/main/resources/db/migration/V2__roles.sql
```

Once `ledger-service` exists these run via Flyway at boot instead, so the schema is versioned with
the code that depends on it.

---

## Standing assertions

These back acceptance criterion AC-05 and should return zero rows / true at any time:

```sql
-- Every entry balances.
SELECT entry_id FROM journal_lines GROUP BY entry_id
HAVING SUM(amount_minor) FILTER (WHERE direction='DEBIT')
    <> SUM(amount_minor) FILTER (WHERE direction='CREDIT');

-- Exactly two lines per entry.
SELECT (SELECT count(*) FROM journal_lines) = 2 * (SELECT count(*) FROM journal_entries);

-- Outbox fully drained (steady state, no relay outage in progress).
SELECT count(*) FROM outbox WHERE published_at IS NULL;
```
