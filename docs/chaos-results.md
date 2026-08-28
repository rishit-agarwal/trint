# Chaos engineering results

**Status: not yet executed.** Outcomes are recorded here only after a run.

Each experiment states a hypothesis and one pass criterion **in advance**.
Injecting a fault and eyeballing a dashboard is not an experiment: without a
criterion fixed beforehand, any outcome can be rationalised afterwards.

## Results

| ID | Experiment | Hypothesis | Pass criterion | Result | Date |
|---|---|---|---|---|---|
| CE-01 | Kill scoring consumer mid-batch | Rebalance, uncommitted offsets redelivered, no loss | Completion → 1.0; lag drains; **zero duplicate entries** | — | — |
| CE-02 | Kill ledger consumer mid-transaction | DB transaction rolls back, offset unacked, message redelivered | **Zero double-postings**; suppressed duplicates may be > 0 | — | — |
| CE-03 | Broker restart (30 s down) | Producers retry, consumers reconnect | Zero lost messages; recovery < 60 s | — | — |
| CE-04 | Postgres freeze (30 s) | Ledger blocks, lag builds, no corruption | **No DLQ growth**; lag drains; reconciliation 100% | — | — |
| CE-05 | Poison message | Dead-lettered, not retried forever | **Partition keeps draining**; no restart loop | — | — |
| CE-06 | Slow model | Breaker opens, transactions degrade | `DEGRADED` appears; **zero dropped transactions** | — | — |
| CE-07 | Outbox relay failure | Rows accumulate durably, drain on resume | Pending climbs then → ~0; audited == committed | — | — |
| CE-08 | 30% packet loss | Idempotent producer retries; no duplicates | **Zero duplicate ledger entries** | — | — |

## Why CE-08 is the one to lead with

Anyone can say *"I enabled `enable.idempotence=true`."* Very few can say *"I
induced 30% packet loss, forced the producer to retry constantly, and measured
that duplicates downstream were still zero."*

Without idempotence this is exactly how duplicates are born: the producer cannot
distinguish *"the write failed"* from *"the ack was lost"*, so it retries a write
that already succeeded. With it, each retry carries the same producer id and
sequence number and the broker discards the redundant copies.

## Running them

Every experiment expects steady load. In one terminal:

```bash
docker compose -f infra/docker-compose.yml \
               -f infra/docker-compose.observability.yml \
               -f infra/docker-compose.load.yml --env-file .env \
               --profile load run --rm k6 run /scripts/lt-02-steady.js
```

In another:

```bash
./scripts/chaos/run-all.sh          # all eight, in order
./scripts/chaos/ce-08-network-partition.sh   # or one at a time
```

CE-07 needs the relay control endpoint, which is profile-gated:

```bash
LEDGER_PROFILES=chaos docker compose -f infra/docker-compose.yml --env-file .env up -d ledger-service
```

Each script writes a Grafana annotation at injection, so a lag spike lines up
with the fault that caused it on dashboard 2 — that panel *is* the
consumer-lag-recovery evidence.

Every script also runs `assert_ledger_intact` at the end. No fault, of any kind,
may leave the ledger unbalanced.
