# Nostro — Transaction Integrity Platform

An event-driven transaction processing platform (Spring Boot · Kafka · Postgres) that enforces
core-banking correctness guarantees end to end, with a fraud model served in-process via ONNX
Runtime — load-tested to breakpoint and chaos-tested under induced failure.

> **The deliverable is not "a repo that runs."** It is a repo that runs *plus a measured evidence
> pack* — throughput ceiling, p99 latency, consumer-lag recovery curve, DLQ rate, reconciliation
> accuracy — where every claim survives the question *"how do you know?"*

---

## Current status

| | |
|---|---|
| **Phase** | 1 of 9 complete · Phase 2 in progress |
| **Test suite** | **179 / 179 passing** (111 Python · 68 Java) · [details](docs/testing.md) |
| **Model** | ✅ Trained on real IEEE-CIS data — **PR-AUC 0.4633**, 2.59× the baseline |
| **Services** | None built yet (Phases 2–5) |
| **Evidence pack** | Model quality measured · throughput / latency / chaos **not yet** |

Model-quality numbers below are measured on the held-out final 20%. Every **performance** number
— throughput, p99 latency, lag recovery, reconciliation — is still blank, and stays blank until
the services exist and the load tests actually run. No estimates, ever.

---

## Why this project exists

Most fraud-detection portfolio projects stop at a notebook with an ROC curve, or at a
tutorial-grade Kafka producer/consumer pair. Neither demonstrates the thing that actually makes a
payments pipeline hard: **the system must be correct when things fail.**

- A duplicate message must not double-debit an account.
- A crash between the DB commit and the Kafka publish must not silently lose an event.
- A single malformed message must not wedge a partition forever.

This targets that gap directly, and pairs it with a real ML component so it reads credibly to both
a backend engineering audience and a data science audience.

---

## Progress tracker

### ✅ Phase 0 — Prerequisites *(complete)*

| Item | Status | Notes |
|---|---|---|
| Git repo, `.gitignore`, `.gitattributes` | ✅ | LF enforced for `*.sh`/Dockerfile — CRLF in an entrypoint fails at `exec` with an opaque error |
| JDK 21 (Temurin) | ✅ | Machine had only JDK 11; installed 21.0.12 |
| Python 3.12 + venv | ✅ | 3.11/3.12 launcher entries were **stale** — pointed at deleted executables. `onnxmltools` has no confirmed 3.13 support, so 3.12 was installed properly |
| ML dependencies | ✅ | pandas 3.0.5, xgboost 3.4.1, onnxmltools 1.16, onnxruntime 1.29, skl2onnx 1.20 |
| Kaggle API credentials | ✅ | Token in the repo-root `.env`; rules accepted. Client 2.2.x needs a single `KAGGLE_API_TOKEN`, not the legacy username + key pair |
| Gradle wrapper | ✅ | 8.14, committed. The `Gradle.Gradle` winget package does not exist, so bootstrapped from the official distribution |
| GNU Make | ✅ | 3.81 |

### ✅ Phase 1 — Basic model & serving contract *(complete)*

The real deliverable here is **not the AUC** — it is `feature_spec.json` plus the parity fixture,
which every later Java decision depends on.

| Item | Status | Notes |
|---|---|---|
| Kaggle download + identity join | ✅ | LEFT join; identity matches only ~24% of rows and that absence is signal |
| Temporal split 70/10/20 | ✅ | Sorted on `TransactionDT`. No shuffle, no k-fold on the time axis |
| Thin baseline features (47) | ✅ | 11 closed-set ops, all reproducible in Java |
| LogisticRegression baseline | ✅ | Guard rail: if XGBoost can't beat it, something is broken |
| XGBoost (`hist`) | ✅ | `scale_pos_weight`, **no SMOTE** |
| Evaluation metrics | ✅ | PR-AUC headline, precision@k, recall@precision, Brier, calibration. **Accuracy computed nowhere** |
| Cost-based thresholds | ✅ | `t_review` / `t_decline` on the *validation* split |
| ONNX export + round-trip check | ✅ | opset 15, verified to 7.75e-07 on the real model |
| `feature_spec.json` contract | ✅ | Ordered features, encoders, thresholds, ONNX I/O metadata |
| Parity fixture | ✅ | Raw held-out rows + expected scores, for the Java gate |
| Generated model card | ✅ | Built from `metrics.json`; cannot drift from the run |
| Synthetic mode | ✅ | Produces a *genuine* contract before Kaggle access exists |
| **Train on real IEEE-CIS data** | ✅ | 590,540 rows · PR-AUC 0.4633 · see [Results](#results) |

### 🔨 Phase 2 — Scaffold & walking skeleton *(in progress)*

| Item | Status | Notes |
|---|---|---|
| Gradle multi-module build | ✅ | Java 21 toolchain pinned explicitly — the machine also has a JDK 11 |
| Dependency version pins | ✅ | Every version verified against real repository metadata, not guessed |
| `common-avro` schemas | ✅ | 4 schemas → 6 generated classes |
| Avro codegen wired | ✅ | `String` not `Utf8`; `timestamp-millis` → `java.time.Instant` |
| Schema round-trip tests | ✅ | 5 tests, including nulls inside nullable-union maps |
| SQL schema + roles | ✅ | `V1__core_schema` / `V2__roles`. Deferred double-entry trigger and append-only `audit_role` **both verified against a live Postgres** — see [docs/database.md](docs/database.md) |
| Flyway wired into ledger-service | ⬜ | Migrations exist and are proven; not yet run by the service at boot |
| Docker Compose (Kafka KRaft, Schema Registry, Postgres 16) | ✅ | All three healthy from cold — see [docs/infrastructure.md](docs/infrastructure.md) |
| `kafka-init` declarative topics | ✅ | 5 topics from `topics.yaml`; partition counts and retention verified; registry set to `BACKWARD` |
| Multi-stage images (non-root UID 10001, read-only rootfs) | ⬜ | |
| Walking skeleton: message in → balanced journal entry out | ⬜ | |

**Gate:** `docker compose up` healthy from cold; one message in, one balanced journal entry out.

### 🔨 Phase 3 — Scoring service & the parity gate *(in progress)*

| Item | Status | Notes |
|---|---|---|
| `FeatureSpec` loader | ✅ | Feature order read from the spec, **never hardcoded**; validates at load |
| `FeatureAssembler` (11 ops) | ✅ | Java twin of `tip_ml.features`, 21 unit tests |
| `OnnxScorer` + session pool | ✅ | Loaded once at boot; refuses a model whose width disagrees with the spec |
| **Parity gate (build-failing)** | ✅ | **max abs diff 8.941e-08** over 10,000 rows vs 1e-5 tolerance · **zero decision disagreements** |
| **ArchUnit label-leakage rule** | ✅ | Verified to actually fire by writing a violating class and confirming the build broke |
| Spring Boot app + Kafka consumer | ✅ | Batch listener, transactional producer, EOS consume→produce |
| Resilience4j breaker + bulkhead → `DEGRADED` | ✅ | 13 tests, including that a failing model **never drops a transaction** |
| Dockerfile (non-root, read-only rootfs) | ✅ | Jammy not Alpine — ONNX Runtime links glibc |
| **Verified end to end** | ✅ | Real message scored through live Kafka — see [docs/scoring.md](docs/scoring.md) |
| Serving latency under load | ⬜ | Belongs to Phase 7; single cold calls are not a measurement |

**Gate:** AC-03 and AC-04 — both **passing**.

### ⬜ Phase 4 — Ledger correctness

Double-entry postings · `transaction_id UNIQUE` idempotency · retry topic with backoff · DLT with
reason headers · **transactional outbox relay** (`FOR UPDATE SKIP LOCKED`) · idempotent producer ·
duplicate-injection control endpoint.

**Gate:** duplicate injection at 5% → zero double-postings.

### ⬜ Phase 5 — Audit & reconciliation

Append-only `audit_log` (UPDATE/DELETE revoked at the Postgres role level, not by convention) ·
dedupe on `(topic, partition, offset)` · `GET /reconcile`.

**Gate:** full held-out replay reconciles at 100.000%.

### ⬜ Phase 6 — Observability

Prometheus + Grafana + kafka-exporter + postgres-exporter + cAdvisor + node-exporter · custom
Micrometer metrics · **explicit** e2e latency buckets · four dashboards provisioned as committed
JSON · five precisely-defined error rates · alert rules.

### ⬜ Phase 7 — Load testing

k6 → `POST /ingest`, remote-writing to Prometheus · LT-01…LT-06 · breakpoint defined precisely as
*the lowest ingest rate at which consumer lag increases monotonically for 3 consecutive minutes* —
not "the rate at which something crashed."

### ⬜ Phase 8 — Chaos engineering

CE-01…CE-08, each with a hypothesis and a pass criterion, run under steady load with Grafana
annotations. CE-08 (30% induced packet loss → zero downstream duplicates) is the headline.

### ⬜ Phase 9 — Evidence pack & documentation

Architecture diagram · resilience table · schema-evolution demo (including a screenshotted
registry *rejection*) · metrics with commit hash and hardware.

### Out of scope

Kubernetes · service mesh · real payment rails or PII · online learning · production authN/authZ ·
autoscaling · a custom UI (Grafana *is* the UI) · Oracle Cloud deploy · multi-arch ARM64 images ·
the separated-host contention run.

---

## Test suite

**179 tests, all passing.** Full breakdown in [docs/testing.md](docs/testing.md).

```bash
cd ml && .venv/Scripts/python -m pytest tests/ -v     # 111 passed
./gradlew test                                        #  68 passed
./scripts/verify-stack.sh                             #  18 passed, 0 failed
```

| Layer | Suite | Tests | Runs against |
|---|---|---|---|
| Feature engineering | `test_features.py` | 25 | — |
| ONNX conversion | `test_onnx_export.py` | 5 | real onnxmltools + xgboost |
| **Committed contract** | `test_artifacts.py` | 26 | the actual `artifacts/model/` files |
| Metrics | `test_evaluate.py` | 20 | — |
| Thresholds | `test_threshold.py` | 15 | — |
| Kaggle auth | `test_kaggle_auth.py` | 20 | — (no network) |
| Avro wire format | `SchemaRoundTripTest` | 5 | generated Avro classes |
| **Python→Java parity** | `ParityTest` | 6 | **the real ONNX model + 10,000 held-out rows** |
| Feature assembler | `FeatureAssemblerTest` | 21 | the committed `feature_spec.json` |
| Architecture rules | `ArchitectureTest` | 4 | compiled scoring bytecode |
| Scoring service | `ScoringServiceTest` | 13 | the real ONNX model |
| **Database schema** | `MigrationSchemaTest` | 19 | **real Postgres 16** (Testcontainers) |
| Deployed topology | `verify-stack.sh` | 18 | the running compose stack |

Two deliberate choices shape this. The database tests run against **real Postgres via
Testcontainers**, not H2 — a `DEFERRABLE` constraint trigger and role privileges do not exist in
an in-memory substitute, so testing against one would let the suite pass while the real invariants
went unverified. And the parity fixture holds **raw source fields**, not a pre-assembled tensor,
so the test exercises the feature assembler rather than just ONNX Runtime.

### Bugs the suite has already caught

Six real defects, each found by a test rather than by luck — including that **Avro 1.12 added a
class-security validator** that would have crash-looped every service container at runtime, and
that `threshold.select()` would silently emit ledger-driving thresholds from a split containing
**zero fraud labels**. Full list in [docs/testing.md](docs/testing.md#bugs-the-suite-has-already-caught).

### Test suites still to be written

| Suite | Phase | Purpose |
|---|---|---|
| `ParityTest` (Java) | 3 | **Build-failing.** Java feature assembly + ONNX vs. `expected_scores.csv`, tolerance 1e-5 |
| `ArchitectureTest` (ArchUnit) | 3 | No reference to `labelIsFraud` from the scoring package |
| Ledger consumer integration | 4 | Duplicate suppression, retry/DLT routing, outbox relay drain under load |
| Reconciliation | 5 | `/reconcile` returns `mismatches: 0` |
| Chaos CE-01…CE-08 | 8 | Each with a hypothesis and a pass criterion |

The double-entry invariant, idempotency constraint and outbox atomicity are already covered by
`MigrationSchemaTest` against real Postgres; what remains for Phase 4 is the *service* behaviour
around them — catching the constraint violation, counting it, and acking.

---

## Repository structure

Target layout. ✅ = exists now · ⬜ = planned.

```
nostro/
├── ml/                                    ✅ Python 3.12 — model & serving contract
│   ├── pyproject.toml                     ✅
│   ├── src/tip_ml/
│   │   ├── config.py                      ✅ paths, split fractions, cost ratio
│   │   ├── data.py                        ✅ Kaggle download, identity join
│   │   ├── split.py                       ✅ temporal 70/10/20 on TransactionDT
│   │   ├── features.py                    ✅ 11 closed-set ops → the contract
│   │   ├── train.py                       ✅ LR baseline + XGBoost
│   │   ├── evaluate.py                    ✅ PR-AUC, P@k, recall@P, Brier
│   │   ├── threshold.py                   ✅ cost-based t_review / t_decline
│   │   ├── export_onnx.py                 ✅ opset 15 + round-trip verification
│   │   ├── parity_fixture.py              ✅ the Java gate's input
│   │   ├── model_card.py                  ✅ generated from metrics.json
│   │   ├── synthetic.py                   ✅ fake data, real contract
│   │   └── pipeline.py                    ✅ one command, end to end
│   └── tests/                             ✅ 30 tests
│
├── artifacts/model/                       ✅ committed — the serving contract
│   ├── model.onnx                         ✅ mounted read-only by the scorer
│   ├── feature_spec.json                  ✅ ordered features, encoders, thresholds
│   ├── metrics.json                       ✅ every measured number
│   ├── model_card.md                      ✅ generated
│   └── parity/
│       ├── rows.jsonl                     ✅ held-out rows as raw source fields
│       ├── expected_scores.csv            ✅ what Python scores them
│       └── expected_features_head.csv     ✅ turns "scores differ" into "column 17 differs"
│
├── gradlew · gradle/wrapper/               ✅ Gradle 8.14, committed
├── settings.gradle.kts                    ✅ modules + Confluent repo
├── build.gradle.kts                       ✅ version pins, Java 21 toolchain
│
├── services/                              🔨 Gradle multi-module
│   ├── common-avro/                       ✅ 4 schemas → 6 generated classes
│   ├── replay-producer/          :8081    ⬜ replay mode + /ingest facade
│   ├── fraud-scoring-service/    :8082    ✅ in-process ONNX, parity gate, breaker
│   ├── ledger-service/           :8083    🔨 SQL migrations done; service pending
│   └── audit-service/            :8084    ⬜ append-only log + /reconcile
│
├── infra/                                 🔨
│   ├── docker-compose.yml                 ✅ kafka, schema-registry, postgres
│   ├── docker-compose.observability.yml   ⬜ prometheus, grafana, exporters
│   ├── docker-compose.load.yml            ⬜ k6, pumba
│   ├── kafka/topics.yaml                  ✅ 5 topics, declarative
│   ├── kafka/create-topics.sh             ✅ idempotent one-shot init
│   ├── prometheus/                        ⬜ scrape config, recording & alert rules
│   └── grafana/provisioning/dashboards/   ⬜ four dashboards as committed JSON
│
├── loadtest/                              ⬜ k6 scenarios LT-01 … LT-06
├── scripts/
│   ├── verify-stack.sh                    ✅ 18 topology assertions
│   ├── wait-healthy.sh                    ⬜
│   └── chaos/ce-01…ce-08.sh               ⬜
├── docs/
│   ├── ml.md                              ⬜ the DS framing
│   ├── load-results.md                    ⬜ populated only from measurements
│   ├── chaos-results.md                   ⬜
│   └── schema-evolution.md                ⬜
├── .env.example                           ✅ committed template
├── .env                                   🔒 gitignored — your credentials
├── Makefile                               ⬜
└── README.md                              ✅ this file
```

---

## Target architecture

```mermaid
flowchart TB
    K6["k6 load driver"] -->|HTTP POST /ingest| RP["replay-producer :8081"]
    RP --> T1(["transactions.raw"])
    T1 --> FS["fraud-scoring-service :8082<br/>in-process ONNX"]
    MDL[("model.onnx<br/>read-only volume")] -.->|loaded at boot| FS
    FS --> T2(["transactions.scored"])
    T2 --> LS["ledger-service :8083"]
    LS -->|same DB TX| PG[("Postgres 16<br/>ledger + outbox + audit")]
    OR["outbox-relay<br/>(thread in ledger-service)"] -.->|polls outbox| PG
    OR --> T5(["ledger.events"])
    LS -->|retryable| T3(["transactions.scored.retry"])
    T3 --> LS
    LS -->|non-retryable| T4(["transactions.scored.DLT"])
    T5 --> AS["audit-service :8084"]
    T4 --> AS
    AS --> PG
    FS -.-> PROM["Prometheus"]
    LS -.-> PROM
    AS -.-> PROM
    RP -.-> PROM
    PROM --> GRAF["Grafana"]
```

---

## Key design decisions

**The ONNX graph contains the model only — never the preprocessing.**
Feature engineering is an ordered list of closed-set ops in `feature_spec.json`, replicated in
Java. Putting a sklearn `ColumnTransformer` inside the graph would make the Java side a black box
and hide the exact failure this project is most at risk from: a silent column reorder produces a
model that runs fine and scores garbage. Keeping preprocessing out means the parity gate exercises
the Java assembler for real.

**No NaNs reach the model.**
Every op carries an explicit fill. XGBoost's native missing-value handling is better modelling,
but it exports to ONNX as `missing_tracks_true` branch metadata — a parity landmine across
runtimes. We trade a little model quality for a guarantee that Python and ONNX walk identical
tree paths.

**Ledger uses outbox + idempotency, not Kafka read-process-write.**
The source PRD asks for both a Kafka read-process-write transaction *and* "never publishes to
Kafka from the request path" — which conflict. Resolution:

- `fraud-scoring-service` **is** consume→produce, so it gets genuine Kafka EOS.
- `ledger-service` has no produce in its happy path; its output is a DB write. It uses one DB
  transaction (journal entry + lines + outbox row), acks only after commit, and relies on
  `journal_entries.transaction_id UNIQUE` for idempotency.

*EOS covers consume→produce inside the cluster; the outbox covers the DB→Kafka boundary EOS cannot
reach. Different failure domains.*

**Accuracy is reported nowhere.**
At a ~3.5% base rate, a model predicting "never fraud" scores 96.5%. Including that number
anywhere invites the reader to anchor on it. ROC-AUC is computed but explicitly demoted for a
related reason.

**Spring Boot 3.5, not 4.1.**
Boot 4 is GA, but Resilience4j's Boot 4 artifact was omitted from its BOM and remained unresolved
as of March 2026 — and the scoring service needs circuit breaker + bulkhead.
`resilience4j-spring-boot3` on Boot 3.5 is mature. Boot 4 is a clean later upgrade.

---

## Quick start

### Model pipeline (works today)

```bash
cd ml
py -3.12 -m venv .venv
.venv/Scripts/python -m pip install -e ".[dev]"

# Run the tests
.venv/Scripts/python -m pytest tests/ -v

# Build the full contract from generated data — no Kaggle needed
.venv/Scripts/python -m tip_ml.pipeline --synthetic

# The real thing (needs a Kaggle token in .env -- see Reproducing the model)
.venv/Scripts/python -m tip_ml.pipeline
```

Both modes emit the identical contract into `artifacts/model/`. Synthetic artifacts are stamped
`"synthetic": true` and the model card carries a warning banner, so they cannot be mistaken for
real ones.

### Everything else

Not built yet — Phases 2–9.

---

## Results

Measured on the held-out final 20% by time (n = 118,109 · 4,064 positives · 3.44% base rate).

Model version `xgb-thin-20260828-6d23e07` · IEEE-CIS · splits 413,378 / 59,053 / 118,109.

### Model quality

| Metric | XGBoost | LR baseline |
|---|---|---|
| **PR-AUC** (headline) | **0.4633** | 0.1788 |
| Brier score | 0.0503 | 0.1790 |
| ROC-AUC *(demoted)* | 0.8922 | 0.8007 |

XGBoost PR-AUC is **2.59×** the logistic-regression baseline.

| Review-queue quality | |
|---|---|
| Precision@100 | **0.920** |
| Precision@500 | 0.894 |
| Precision@1000 | 0.869 |

| Recall at fixed precision | Recall | Threshold |
|---|---|---|
| precision ≥ 0.50 | 0.4269 | 0.7589 |
| precision ≥ 0.90 | 0.1550 | 0.9888 |

**Accuracy is not reported.** At a 3.44% base rate, "never fraud" scores 96.56%.

### An honest note on early stopping

The first run capped at 400 boosting rounds with validation AUC-PR still climbing, so the cap
— not the validation curve — was choosing the model. Raising the ceiling to 3,000 let early
stopping actually decide, and it selected **1,417 rounds**. The result is instructive:

| | 400 rounds (capped) | 1,417 rounds (early-stopped) |
|---|---|---|
| Validation PR-AUC | 0.5579 | **0.5927** |
| **Test PR-AUC** | **0.4699** | 0.4633 |
| Brier | 0.0777 | **0.0503** |
| Precision@100 | 0.890 | **0.920** |

More rounds improved validation PR-AUC and produced a better-calibrated, better-ranked model at
the top of the queue — while *slightly reducing* test PR-AUC. That gap is the temporal split
doing its job: validation sits immediately after train in time, test is the later 20%, and fraud
patterns drift between the two windows. A validation-optimal model is not automatically
test-optimal, and the 0.129 validation-to-test gap is the size of that drift.

**The 400-round model is not adopted despite scoring higher on test.** Choosing the round count
because it scores better on the held-out set *is* test-set selection — precisely the leakage the
temporal split exists to prevent. The reported model is the one validation chose, and the test
number is whatever it turns out to be.

### Serving

| Check | Result |
|---|---|
| ONNX round-trip fidelity | **max abs diff 7.75e-07** over 5,000 rows (tolerance 1e-6) |
| ONNX output shape | Plain `[N, 2]` float32 tensor — no ZipMap |
| Batched vs per-record inference | Identical scores |
| Model size | 1.3 MB, opset 15 |
| Parity fixture | 10,000 held-out rows · 35 raw source fields each |
| Feature count | 47, across 11 distinct ops |
| Test suites | **35 / 35 passing** (30 Python · 5 Java) |

### Decision thresholds

| Threshold | Value | Basis |
|---|---|---|
| `t_review` | 0.058224 | Minimises `100·FN + 1·FP` on validation |
| `t_decline` | 0.969012 | First point sustaining precision ≥ 0.90 |

At `t_review` the model flags **40.2% of traffic** at precision 0.079 for recall 0.920
(TP 3,740 · FP 43,760 · FN 324).

That review queue is operationally absurd — nobody manually reviews four transactions in ten —
and it is the 100:1 false-negative-to-false-positive cost ratio behaving exactly as instructed.
The ratio is **an assumption, not a measurement**; in a real deployment it comes from the business
(chargeback cost, recovery rate, analyst-hours per review, the lifetime cost of a false decline).
It is left visible rather than quietly tuned to a flattering number, because the number it
produces is the honest consequence of the stated assumption. Substitute a real ratio in
`tip_ml/config.py` and re-run `tip_ml.threshold`.

### Performance — **not yet measured**

| Metric | Value | Conditions |
|---|---|---|
| Sustained throughput | — msg/s | LT-02, `full` profile, 6 partitions |
| Breakpoint | — msg/s | LT-03, lag-growth definition |
| e2e p50 / p95 / p99 | — / — / — ms | at sustained rate |
| Inference p99 (in-process) | — ms | batch size — |
| Consumer lag recovery | — s | after CE-01, from — peak lag |
| Reconciliation accuracy | — % | full held-out replay, n = — |

Hardware: — · Commit: — · Date: —

These stay blank until the services exist and the load tests actually run.

---

## Reproducing the model

Nothing is blocked. To retrain from scratch on another machine:

```bash
cp .env.example .env          # then paste your Kaggle token into KAGGLE_API_TOKEN
cd ml
py -3.12 -m venv .venv
.venv/Scripts/python -m pip install -e ".[dev]"

.venv/Scripts/python -m tip_ml.check_kaggle   # verify access first
.venv/Scripts/python -m tip_ml.pipeline       # download -> split -> train -> ONNX -> parity
```

Add `--synthetic` to build the identical contract from generated data with no Kaggle account at
all — useful for CI, or for working on the Java side without a 1.2 GB download.

### Kaggle access, and two traps

Getting a token requires a browser, but the credentials then live in the repo-root `.env`, not
your home directory. `check_kaggle` verifies four things independently:

| Stage | Failure | Actual cause |
|---|---|---|
| Credentials present | — | Nothing in `.env`, env vars, or `~/.kaggle` |
| Client initialised | — | Malformed value (stray quotes, whitespace) |
| File listing | **401** | Token wrong, revoked, or in the wrong variable |
| **Download authorised** | **403** | Competition rules not accepted — *credentials are fine* |

Both traps produce a confidently wrong "everything is fine":

- `KaggleApi.authenticate()` performs **no round trip**. It only loads credentials and succeeds
  with a completely invalid token, so it can never be treated as verification.
- **Listing competition files does not require accepting the rules.** File metadata is public, so
  a listing-based check returns 200 for an account that has never accepted them — and the
  download fails afterwards, long after the credentials were declared good. Only the fourth stage
  actually probes the download endpoint (streamed and closed immediately, so success costs a
  redirect rather than a gigabyte).

The current client (2.2.x) also uses a **single opaque token** (`KAGGLE_API_TOKEN`), not the older
username + 32-hex-key pair. A new-style token left in `KAGGLE_KEY` is promoted automatically. This
is worth flagging because the failure misleads: such a token still authenticates against the
legacy REST host (`HTTP 200` from `www.kaggle.com/api/v1`) while the 2.2.x client's calls to
`api.kaggle.com` return **401** — which reads like a bad key and tempts you to regenerate a
perfectly good token.

---

## Documentation

| Document | Covers |
|---|---|
| [docs/database.md](docs/database.md) | Ledger schema, the deferred constraint trigger, the outbox pattern, append-only enforcement, and the verification run behind each claim |
| [docs/scoring.md](docs/scoring.md) | The serving contract, the parity gate, why the label never enters the service, and where EOS applies versus the outbox |
| [docs/testing.md](docs/testing.md) | The 135-test suite, what each layer defends, the six bugs it has caught, and where a strict assertion would have been the wrong one |
| [docs/infrastructure.md](docs/infrastructure.md) | Compose stack, Kafka KRaft listeners, topic declarations, startup ordering, Windows/Docker Desktop notes |
| [artifacts/model/model_card.md](artifacts/model/model_card.md) | Dataset, split, metrics, thresholds, limitations — generated from `metrics.json`, so it cannot drift |

---

## Dataset

**IEEE-CIS Fraud Detection** (Kaggle) — ~590k transactions, ~3.5% positive rate, 434 columns
across `train_transaction` and `train_identity`, joined on `TransactionID`.

Only the labelled `train_*` files are used; the competition's `test_*` files have no labels. Our
held-out set is the final 20% of the labelled data **by time**, which is exactly what the replay
producer streams.

---

## Licence

Not yet specified.
