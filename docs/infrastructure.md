# Infrastructure

Docker Compose only — no Kubernetes, no service mesh. Three layered files:

| File | Contains | Status |
|---|---|---|
| `infra/docker-compose.yml` | Kafka (KRaft), Schema Registry, Postgres, the four services | ✅ infra up; services pending |
| `infra/docker-compose.observability.yml` | Prometheus, Grafana, exporters | ⬜ Phase 6 |
| `infra/docker-compose.load.yml` | k6, pumba | ⬜ Phase 7 |

```bash
docker compose -f infra/docker-compose.yml --env-file .env up -d
```

Variables come from the repo-root `.env`, which Compose reads natively — the same file that holds
the Kaggle token.

---

## Kafka in KRaft mode

A single node acting as both broker and controller. No ZooKeeper.

### Listeners — and the bug worth knowing about

Kafka has two distinct listener settings, and conflating them produces a failure that looks like
nothing is wrong:

- **`KAFKA_LISTENERS`** — what the broker *binds* to.
- **`KAFKA_ADVERTISED_LISTENERS`** — what clients are *told to dial*.

```yaml
KAFKA_LISTENERS: INTERNAL://0.0.0.0:9093,EXTERNAL://0.0.0.0:9092,CONTROLLER://0.0.0.0:29093
KAFKA_ADVERTISED_LISTENERS: INTERNAL://kafka:9093,EXTERNAL://localhost:9092
```

The first version of this file bound `INTERNAL://kafka:9093` — naming the host. That binds **only
the interface `kafka` resolves to**, so nothing inside the container could reach the broker on
`localhost`. The healthcheck used `localhost:9093` and therefore failed forever, `kafka-init`
never ran, and Compose reported `dependency failed to start: container tip-kafka is unhealthy`.

What made it costly to diagnose: **the broker logs contained no errors at all.** Kafka was
running perfectly. Only the diagnostic path was broken.

```
$ docker exec tip-kafka kafka-topics --bootstrap-server localhost:9093 --list
ERROR TimeoutException: Timed out waiting for a node assignment

$ docker exec tip-kafka kafka-topics --bootstrap-server kafka:9093 --list
(empty — success)
```

**Bind to `0.0.0.0`, advertise a routable hostname.** Two listeners are needed because a client
resolves whatever it is told: advertising `kafka` to the host would send it to a name that does
not resolve outside the compose network, and advertising `localhost` internally would send
containers to themselves.

### Single-broker settings

| Setting | Value | Production value |
|---|---|---|
| `offsets.topic.replication.factor` | 1 | 3 |
| `transaction.state.log.replication.factor` | 1 | 3 |
| `transaction.state.log.min.isr` | 1 | 2 |
| `auto.create.topics.enable` | **false** | false |

**What `acks=all` guarantees at RF=1: nothing about durability across broker loss.** It confirms
the write reached the one replica's log. There is no second copy. The production answer is RF=3
with `min.insync.replicas=2`, which is what makes `acks=all` mean "survives a broker failure".

`auto.create.topics.enable=false` is deliberate: auto-created topics silently take broker defaults
(usually one partition), so a typo in a topic name produces a new, wrongly-configured topic
instead of an error.

---

## Topics

Declared in [`infra/kafka/topics.yaml`](../infra/kafka/topics.yaml), created by the `kafka-init`
one-shot container, which must exit 0 before any service starts. Creation is idempotent
(`--if-not-exists`), so `up` on an existing volume is a no-op.

### Verified against the running broker

| Topic | Partitions | Retention | Purpose |
|---|---|---|---|
| `transactions.raw` | 6 | 7d | Ingested, pre-scoring |
| `transactions.scored` | 6 | 7d | Scored, consumed by ledger |
| `transactions.scored.retry` | 6 | 7d | Retryable failures, after backoff |
| `transactions.scored.DLT` | 3 | 30d | Non-retryable, reason in a header |
| `ledger.events` | 6 | 30d | Published by the outbox relay |

Schema Registry compatibility: `BACKWARD` (verified: `{"compatibilityLevel":"BACKWARD"}`).

**Partitions = 6** on the main path because partition count is the unit of consumer parallelism —
a topic with N partitions supports at most N useful consumers in a group — and it can be increased
but never decreased. Six leaves room to scale `fraud-scoring` to six instances without a topic
rebuild.

**The DLT keeps 30 days** because a poison message is evidence, and evidence deleted after a week
is not much use in a post-mortem.

**Key = `accountRef`** on every topic, so all events for one account land on the same partition
and preserve per-account ordering. Ordering *across* accounts is neither required nor provided.

---

## Startup ordering

Every dependency uses `condition: service_healthy`, never bare `depends_on`. Bare `depends_on`
only waits for a container to **start**, which for Kafka means "the JVM has begun booting" —
services then race it and fail on first connect.

```
postgres ──(healthy)──┐
kafka ────(healthy)──→ schema-registry ──(healthy)──→ kafka-init ──(exit 0)──→ services
```

Healthchecks are chosen to test the thing that matters, not the cheapest thing:

| Service | Check | Why not simpler |
|---|---|---|
| kafka | `kafka-topics --list` | A bound socket does not mean metadata has loaded |
| schema-registry | `GET /subjects` | Process up ≠ registry serving |
| postgres | `pg_isready` | — |

---

## Resource limits

Sized for the 16 GB / 12-core development host. The PRD's `lean` profile is not needed here.

| Container | Memory | CPUs | Heap |
|---|---|---|---|
| kafka | 2g | 2.0 | 1g |
| postgres | 1g | 1.0 | `shared_buffers=256MB` |
| schema-registry | 512m | 0.5 | 384m |

Postgres runs with `pg_stat_statements` preloaded and `log_min_duration_statement=500`, so the
outbox relay's 200 ms polling is observable rather than a mystery.

---

## Windows / Docker Desktop notes

- **Line endings.** `.gitattributes` forces LF on `*.sh` and Dockerfiles. A CRLF shebang fails at
  `exec` time with an opaque "no such file or directory" that names the interpreter, not the file.
- **Schema Registry is published on host port 8085**, not 8081, because `replay-producer` claims
  8081 on the host. Inside the network it is still `schema-registry:8081`.
- **Docker Desktop must be running.** The engine is not a background service; if the pipe
  `//./pipe/dockerDesktopLinuxEngine` is missing, start Docker Desktop and wait for the engine
  before `compose up`. It crashed once during this build and needed a manual relaunch.
- **Pumba** (Phase 8) needs the socket mounted as `//var/run/docker.sock` — the doubled leading
  slash is required on Windows.

---

## Current state

```
$ docker compose -f infra/docker-compose.yml --env-file .env ps

NAME                  STATE     STATUS
tip-kafka             running   Up (healthy)
tip-postgres          running   Up (healthy)
tip-schema-registry   running   Up (healthy)
tip-kafka-init        exited    Exited (0)
```

Cold-start-to-healthy has not been formally timed yet; that number belongs to AC-01 and goes in
the README once the services are in the file and `scripts/wait-healthy.sh` exists.
