# Nostro — Transaction Integrity Platform

[![CI](https://github.com/BoxBob/nostro/actions/workflows/ci.yml/badge.svg)](https://github.com/BoxBob/nostro/actions/workflows/ci.yml)

An event-driven transaction processing platform (Spring Boot · Kafka · Postgres) that enforces
core-banking correctness guarantees end to end, with a fraud model served in-process via ONNX
Runtime.

> **The deliverable is not "a repo that runs."** It is a repo that runs *plus a measured evidence
> pack* — where every claim survives the question *"how do you know?"*

---

## Current status

| | |
|---|---|
| **Code** | All 9 phases implemented · 4 services · 12-container stack |
| **Tests verified** | **210 passing** (111 Python · 99 Java) · [details](docs/testing.md) |
| **Model** | Trained on real IEEE-CIS · **PR-AUC 0.4633**, 2.59× baseline |
| **Parity gate** | **max\|java−python\| = 8.941e-08** over 10,000 rows · zero decision disagreements |
| **Throughput** | **~350 msg/s sustained** · ledger-bound, not inference-bound · [LT-02](docs/load-results.md) |
| **Measured** | Model quality · ledger correctness · scoring e2e · LT-01, LT-02 |
| **Not measured** | **LT-03–LT-06, chaos outcomes** — see below |

### What is measured, and what is not

`AuditServiceTest`, LT-01 and LT-02 were all in the "written but never run" category until this
machine had Docker memory to spare. Running them cost three startup-blocking defects, all fixed:
the audit service could not dedupe by `event_id` at all, `ledger-service` could not construct its
Spring context, and `gradlew` plus every `scripts/*.sh` was committed non-executable. See
[what the suite caught](docs/testing.md#bugs-the-suite-has-already-caught).

**Every number in this README was observed in a real run.** [docs/load-results.md](docs/load-results.md)
now carries LT-01 and LT-02 with full provenance.

Still unrun: **LT-03 through LT-06** (breakpoint ramp, spike, soak, scale-out) and all eight chaos
experiments, so [docs/chaos-results.md](docs/chaos-results.md) remains a template with blank cells.
Those cells stay blank rather than estimated.

---

## Why this project exists

Most fraud-detection portfolio projects stop at a notebook with an ROC curve, or a tutorial-grade
producer/consumer pair. Neither demonstrates the thing that makes a payments pipeline hard:
**the system must be correct when things fail.**

- A duplicate message must not double-debit an account.
- A crash between the DB commit and the Kafka publish must not silently lose an event.
- A single malformed message must not wedge a partition forever.

---

## Architecture

```mermaid
flowchart TB
    K6["k6 load driver"] -->|POST /ingest| RP["replay-producer :8081"]
    RP --> T1(["transactions.raw"])
    T1 --> FS["fraud-scoring :8082<br/>in-process ONNX"]
    MDL[("model.onnx<br/>read-only mount")] -.->|loaded at boot| FS
    FS --> T2(["transactions.scored"])
    T2 --> LS["ledger-service :8083"]
    LS -->|same DB TX| PG[("Postgres 16")]
    OR["outbox relay"] -.->|FOR UPDATE SKIP LOCKED| PG
    OR --> T5(["ledger.events"])
    LS -->|retryable| T3(["...scored.retry"])
    T3 --> LS
    LS -->|non-retryable| T4(["...scored.DLT"])
    T5 --> AS["audit-service :8084"]
    T4 --> AS
    AS --> PG
    FS -.-> PROM["Prometheus"]
    LS -.-> PROM
    PROM --> GRAF["Grafana · 4 dashboards"]
```

---

## The four decisions that define this system

**1. The ONNX graph contains the model only — never the preprocessing.**
Feature engineering is an ordered list of 11 closed-set ops in `feature_spec.json`, replicated in
Java. A sklearn pipeline baked into the graph would make the Java side a black box and hide the
exact failure this project is most at risk from: a silent column reorder produces a model that
runs fine, returns plausible probabilities, and scores garbage. Keeping preprocessing out is what
lets the parity gate exercise the assembler for real.

**2. EOS where it fits; the outbox where it doesn't.**
`fraud-scoring` is a consume→produce stage, so it gets genuine Kafka exactly-once.
`ledger-service` produces nothing on its happy path — its output is a database write — so it uses
a transactional outbox and `transaction_id UNIQUE` instead. *EOS covers consume→produce inside the
cluster; the outbox covers the DB→Kafka boundary EOS cannot reach.* Different failure domains.

**3. Correctness lives in the database, not in application code.**
A `DEFERRABLE INITIALLY DEFERRED` trigger enforces double-entry balance at COMMIT. `audit_log` is
append-only because `audit_role` holds no UPDATE or DELETE grant. An application check is bypassed
by the next caller who forgets it; a constraint is not.

**4. A transaction is never dropped because the model is unhealthy.**
Breaker open, bulkhead full, session crashed — every record still comes out, as `DEGRADED` with
`riskScore=null`, which the ledger posts to SUSPENSE. Null rather than `0.0` deliberately: zero
reads as *very low risk* and would auto-approve; null says *unknown*.

---

## Results

### Model quality — measured

Held-out final 20% by time: n = 118,109 · 4,064 fraud · **3.44% base rate**.

| Metric | XGBoost | LR baseline |
|---|---|---|
| **PR-AUC** (headline) | **0.4633** | 0.1788 |
| Brier score | 0.0503 | 0.1790 |
| ROC-AUC *(demoted)* | 0.8922 | 0.8007 |
| Precision@100 | **0.920** | 0.880 |
| Precision@500 | 0.894 | 0.460 |
| Recall @ precision ≥ 0.50 | 0.4269 | 0.0364 |

**Accuracy is not reported.** At a 3.44% base rate, "never fraud" scores 96.56%.

ROC-AUC is shown but demoted, and the numbers show why: 0.8922 is only **1.78×** better than a
coin flip, while PR-AUC 0.4633 is **13.5×** better than random guessing (which scores the base
rate, 0.034). At 1:28 imbalance the false-positive-rate denominator is dominated by the negative
class, so ROC-AUC stays flattering for a review queue that is mostly noise.

<details>
<summary>Class distribution across the temporal split</summary>

| Split | Rows | Fraud | Fraud % | Imbalance |
|---|---|---|---|---|
| Train | 413,378 | 14,538 | 3.517% | 1:27 |
| Validation | 59,053 | 2,061 | 3.490% | 1:27 |
| Test | 118,109 | 4,064 | 3.441% | 1:28 |
| **Total** | **590,540** | **20,663** | **3.499%** | **1:27** |

Stable across all three — the split did not accidentally carve off a period with a different fraud
regime.
</details>

### An honest note on early stopping

The first run capped at 400 boosting rounds with validation AUC-PR still climbing, so the *cap*
was choosing the model. Raising the ceiling let early stopping decide, and it picked 1,417:

| | 400 rounds | 1,417 rounds |
|---|---|---|
| Validation PR-AUC | 0.5579 | **0.5927** |
| **Test PR-AUC** | **0.4699** | 0.4633 |
| Brier | 0.0777 | **0.0503** |
| Precision@100 | 0.890 | **0.920** |

More rounds improved validation, calibration and top-of-queue precision while *slightly reducing*
test PR-AUC. That gap is the temporal split working: validation sits immediately after train, test
is the later 20%, and fraud patterns drift between them.

**The 400-round model is not adopted despite its higher test score.** Choosing the round count
because it scores better on held-out data *is* test-set selection — the exact leakage the temporal
split exists to prevent. The reported model is the one validation chose.

### Serving — measured

| Check | Result |
|---|---|
| **Python→Java parity** | **max abs diff 8.941e-08** over 10,000 rows (tolerance 1e-5) |
| **Decision disagreements** | **0** — no transaction lands in a different band |
| ONNX round-trip | 7.75e-07 over 5,000 rows |
| Model load time | **0.485 s** (PRD budget < 3 s) |
| End-to-end scoring | Verified through live Kafka |

### Performance — measured (LT-01, LT-02)

**Sustained end-to-end capacity is ~350 msg/s, set by the ledger's database
writes — not by ONNX inference.**

| Stage | Throughput | Latency p50 / p95 / p99 |
|---|---|---|
| Ingest (HTTP `/ingest`) | **498.85 req/s**, 0 failures in 448,940 | 5.38 / 13.2 / — ms |
| Scoring (in-process ONNX) | 480 msg/s, lag drains to 0 | **0.75 / 2.01 / 3.30 ms** |
| **Ledger (bottleneck)** | **349.86 commits/s** | 1.72 / 4.50 / **8.14 ms** |

| Metric | Value | Conditions |
|---|---|---|
| Sustained throughput | **~350 msg/s** | ledger-bound; LT-02 ran at 500 and fell behind |
| e2e p50 / p95 / p99 | **> 30 s** | *above breakpoint* — see below |
| Mean e2e latency | 431 s | 16,077 of 331,646 observations within 30 s |
| Message loss | **0** | 450,122 consumed = 450,122 produced |
| DLT messages | **0** | |
| Lag recovery after 15 min overload | **270 s** ledger · 630 s audit | drains at 356–597 msg/s |

Hardware: AMD Ryzen 5 5600H (6C/12T), Docker limited to 4 CPUs / 7.76 GiB ·
Commit: `258430e` + this run's fixes · Date: 2026-09-01

**The e2e numbers are bad on purpose, and they are the interesting part.** Every
individual stage is single-digit milliseconds. Run the pipeline above its
breakpoint and end-to-end latency still collapses into minutes, because the time
is spent *queued*, not *processing* — while `/ingest` keeps returning `202
Accepted` at a 13 ms p95. That is exactly why the breakpoint is defined on
consumer lag rather than response time. Full analysis, including why ledger lag
floors at 6 rather than 0 in an exactly-once pipeline, is in
[docs/load-results.md](docs/load-results.md).

LT-03 through LT-06 and the chaos experiments remain unrun.

---

## Test suite — 210 verified

```bash
cd ml && .venv/Scripts/python -m pytest tests/ -q   # 111 passed
./gradlew test                                      #  99 passed
./scripts/verify-stack.sh                           #  20 topology assertions
```

The 99 Java results carry **zero failures, zero errors and zero skips** — worth stating
separately, because a skipped test is the quiet way a suite overstates its own coverage. The
one suite that does not run is named in the table below rather than silently skipped.

| Layer | Suite | Tests | Runs against |
|---|---|---|---|
| Feature engineering | `test_features.py` | 25 | — |
| ONNX conversion | `test_onnx_export.py` | 5 | real onnxmltools + xgboost |
| **Committed contract** | `test_artifacts.py` | 26 | the actual `artifacts/model/` files |
| Metrics | `test_evaluate.py` | 20 | — |
| Thresholds | `test_threshold.py` | 15 | — |
| Kaggle auth | `test_kaggle_auth.py` | 20 | — |
| Avro wire format | `SchemaRoundTripTest` | 5 | generated classes |
| **Python→Java parity** | `ParityTest` | 6 | **real ONNX model, 10,000 rows** |
| Feature assembler | `FeatureAssemblerTest` | 21 | the committed spec |
| Architecture rules | `ArchitectureTest` | 4 | compiled bytecode |
| Scoring service | `ScoringServiceTest` | 13 | the real ONNX model |
| **Database schema** | `MigrationSchemaTest` | 19 | **real Postgres 16** |
| **Ledger service** | `LedgerServiceIntegrationTest` | 14 | **real Postgres 16** |
| **Audit & reconciliation** | `AuditServiceTest` | 17 | **real Postgres 16** |
| Deployed topology | `verify-stack.sh` | 20 | the running stack |

Database tests run against **real Postgres via Testcontainers, not H2** — a `DEFERRABLE`
constraint trigger and role privileges do not exist in an in-memory substitute, so testing against
one would let the suite pass while the real invariants went unverified.

### Bugs the suite caught

Each was a real defect found by a test rather than by luck. Full list in
[docs/testing.md](docs/testing.md#bugs-the-suite-has-already-caught).

| Found by | Defect |
|---|---|
| Stack bring-up | **`ledger-service` could never start** — `ledgerErrorHandler` needed a `KafkaTemplate<String, ScoredTransaction>` bean that was never defined, so context refresh failed |
| `AuditServiceTest` | **`AuditService` could not dedupe by `event_id` at all** — the `DuplicateKeyException` recovery path was unreachable on PostgreSQL, turning a relay redelivery into an infinite poison-pill loop |
| `SchemaRoundTripTest` | **Avro 1.12 added a class-security validator** — would have crash-looped every service container on its first message |
| `test_threshold.py` | `threshold.select()` silently emitted ledger-driving thresholds from a split containing **zero fraud labels** |
| `ArchitectureTest` | Caught **my own code** copying `labelIsFraud` onto the scored record — see below |
| `test_evaluate.py` | `recall_at_precision` could report a recall at a precision *below* the one requested |
| Stack bring-up | `KAFKA_LISTENERS: INTERNAL://kafka:9093` binds only that interface, so `localhost` was unreachable inside the container — **while Kafka logged no errors and worked perfectly** |

**The label-leakage guard caught the author.** An earlier `ScoringService` copied `labelIsFraud`
through to the scored record and the build failed. The rule was right: merely touching the
accessor puts the scoring path one character from using ground truth, and a model that reads the
answer produces spectacular offline metrics while nothing fails. The label now never enters the
service; offline evaluation joins on `transactionId` against the held-out split already on disk.

The rule was then *verified to actually fire* — by writing a violating class, confirming the build
broke, and deleting it. A rule that has never failed may be passing vacuously.

---

## Running it

### Prerequisites

| Need | Why it bites |
|---|---|
| **JDK 21** | Gradle run on JDK 11 fails with `Could not resolve spring-boot-gradle-plugin:3.5.16` — which reads like a network fault, not a JVM version fault. Point `JAVA_HOME` at 21 before anything else. |
| **Python 3.12** | `onnxmltools` has no confirmed 3.13 support, and the ONNX export is the serving contract. |
| **Docker with ~8 GB** | Below roughly 2 GB free the engine wedges rather than reporting pressure. |
| **GNU Make + Git Bash** | On Windows the `make` targets and every `scripts/*.sh` assume a POSIX shell. |

```bash
export JAVA_HOME="/c/Program Files/Eclipse Adoptium/jdk-21.0.12.101-hotspot"   # Git Bash
./gradlew --version            # must report JVM 21
```

**Memory matters.** The full stack needs ~8 GB available to Docker. Start it staged, not all at
once.

```bash
# 1. Model contract (synthetic needs no Kaggle account)
make venv
make model-synthetic          # or: make model, with a Kaggle token in .env

# 2. Tests — includes the build-failing parity gate
make test

# 3. Infrastructure, then services
make infra                    # Kafka, Schema Registry, Postgres, topics
make up                       # + the four services
make verify                   # assert topology matches infra/
make wait-healthy             # measures cold-start-to-healthy (AC-01)

# 4. Observability, when you want it
make observability            # Grafana on :3000

# 5. Measure
make fixtures
make load SCENARIO=lt-02-steady
make chaos EXPERIMENT=ce-08-network-partition
make reconcile
```

Credentials live in a gitignored repo-root `.env` (`cp .env.example .env`), which Docker Compose
reads natively. `make help` lists everything.

---

## Repository structure

```
nostro/
├── ml/                                  Python 3.12 — model and serving contract
│   ├── src/tip_ml/                      data · split · features · train · evaluate
│   │                                    threshold · export_onnx · parity_fixture
│   └── tests/                           111 tests
├── artifacts/model/                     the committed serving contract
│   ├── model.onnx  feature_spec.json  model_card.md  metrics.json
│   └── parity/rows.jsonl  expected_scores.csv
├── services/
│   ├── common-avro/                     4 schemas → 6 generated classes
│   ├── replay-producer/        :8081    replay + /ingest facade + duplicate injection
│   ├── fraud-scoring-service/  :8082    in-process ONNX · parity gate · breaker
│   ├── ledger-service/         :8083    double-entry · idempotency · outbox relay
│   └── audit-service/          :8084    append-only log · /reconcile
├── infra/
│   ├── docker-compose.yml               core + services
│   ├── docker-compose.observability.yml Prometheus · Grafana · 4 exporters
│   ├── docker-compose.load.yml          k6 · pumba
│   ├── kafka/topics.yaml                5 topics, declarative
│   ├── prometheus/rules/                recording + alert rules
│   └── grafana/                         4 dashboards, 37 panels, as committed JSON
├── loadtest/                            LT-01 … LT-06
├── scripts/
│   ├── verify-stack.sh                  20 topology assertions
│   ├── wait-healthy.sh                  cold-start timing
│   └── chaos/                           CE-01 … CE-08 + run-all
├── docs/                                database · infrastructure · scoring · testing
│                                        load-results · chaos-results
├── Dockerfile                           one file, parameterised by SERVICE
└── Makefile
```

---

## Documentation

| Document | Covers |
|---|---|
| [docs/database.md](docs/database.md) | Schema, the deferred trigger, outbox pattern, append-only enforcement, verification runs |
| [docs/scoring.md](docs/scoring.md) | Serving contract, parity gate, why the label never enters the service, EOS vs outbox |
| [docs/infrastructure.md](docs/infrastructure.md) | Compose, Kafka listeners, topic rationale, startup ordering, Windows notes |
| [docs/testing.md](docs/testing.md) | What each layer defends, bugs caught, where a strict assertion would be wrong |
| [docs/load-results.md](docs/load-results.md) | Breakpoint definition, contention caveat, blank results table |
| [docs/chaos-results.md](docs/chaos-results.md) | Eight experiments with hypotheses and pass criteria |
| [artifacts/model/model_card.md](artifacts/model/model_card.md) | Generated from `metrics.json`, so it cannot drift |

---

## Two CV framings

**Backend / core banking**

> Designed and built an event-driven transaction processing platform (Spring Boot, Kafka,
> Postgres) modelling the correctness guarantees a core banking pipeline needs — idempotent
> producers, a **transactional outbox closing the dual-write gap** between the ledger and Kafka,
> and exactly-once consumer semantics — with double-entry balance enforced by a deferred database
> constraint and an append-only audit log enforced by role privilege rather than convention.

**Data science / MLE**

> Trained a gradient-boosted fraud model on 590k real transactions with a strict temporal split,
> tuned against PR-AUC and precision-at-k rather than accuracy at a 3.4% base rate, then
> productionised it behind a Kafka serving layer with in-process ONNX inference — **verifying
> Python↔Java scoring parity to 8.9e-08 across 10,000 held-out transactions** with zero decision
> disagreements, enforced as a build-failing gate.

---

## Out of scope

Kubernetes · service mesh · real payment rails or PII · online learning · production authN/authZ ·
autoscaling · a custom UI (Grafana *is* the UI) · Oracle Cloud deploy · multi-arch ARM64 images ·
the separated-host contention run.

Replication factor is 1 throughout — a single-broker constraint. Worth being precise about: at
RF=1, `acks=all` confirms the write reached the one replica's log and guarantees **nothing** about
surviving broker loss. The production answer is RF=3 with `min.insync.replicas=2`.
