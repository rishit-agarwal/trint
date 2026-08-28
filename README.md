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
| **Test suite** | 35 / 35 passing (30 Python · 5 Java) |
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

### ⬜ Phase 3 — Scoring service & the parity gate

`fraud-scoring-service` · pooled `OrtSession` loaded once at boot · `FeatureAssembler` reading
order **from the spec, never hardcoded** · batch tensor per poll · Resilience4j circuit breaker +
bulkhead → `DEGRADED`, never drop · Kafka EOS (consume→produce).

**Gate:** parity test < 1e-5 (build-failing) · ArchUnit label-leakage rule · serving latency
targets measured.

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

## Test suite — as it stands right now

```
$ cd ml && .venv/Scripts/python -m pytest tests/ -v

tests/test_features.py::TestCanonicalKey::test_integral_float_formats_without_decimal_point PASSED
tests/test_features.py::TestCanonicalKey::test_missing_variants_collapse_to_one_key       PASSED
tests/test_features.py::TestCanonicalKey::test_strings_are_trimmed_and_lowercased         PASSED
tests/test_features.py::TestCanonicalKey::test_fractional_float_keeps_precision           PASSED
tests/test_features.py::TestCanonicalKey::test_vectorised_matches_scalar                  PASSED
tests/test_features.py::TestSpec::test_spec_is_json_serialisable                          PASSED
tests/test_features.py::TestSpec::test_feature_names_are_unique                           PASSED
tests/test_features.py::TestSpec::test_declared_count_matches_actual                      PASSED
tests/test_features.py::TestSpec::test_every_op_is_known                                  PASSED
tests/test_features.py::TestSpec::test_every_referenced_encoder_exists                    PASSED
tests/test_features.py::TestTransform::test_shape_and_dtype                               PASSED
tests/test_features.py::TestTransform::test_output_is_always_finite                       PASSED
tests/test_features.py::TestTransform::test_all_null_frame_still_produces_a_full_vector    PASSED
tests/test_features.py::TestTransform::test_missing_column_entirely_is_tolerated          PASSED
tests/test_features.py::TestTransform::test_rows_are_independent                          PASSED
tests/test_features.py::TestTransform::test_batch_size_does_not_change_scores              PASSED
tests/test_features.py::TestLeakage::test_encoders_derive_from_train_only                 PASSED
tests/test_features.py::TestLeakage::test_label_column_is_never_a_feature_source          PASSED
tests/test_features.py::TestLeakage::test_unseen_category_falls_back_not_crashes          PASSED
tests/test_features.py::TestOps::test_cents_fraction                                      PASSED
tests/test_features.py::TestOps::test_log1p                                               PASSED
tests/test_features.py::TestOps::test_time_cyclical_wraps                                 PASSED
tests/test_features.py::TestOps::test_one_hot_is_mutually_exclusive                       PASSED
tests/test_features.py::TestOps::test_email_match_flags_agreement                         PASSED
tests/test_features.py::TestOps::test_null_count_rises_with_missingness                   PASSED
tests/test_onnx_export.py::test_conversion_succeeds                                       PASSED
tests/test_onnx_export.py::test_input_shape_matches_spec                                  PASSED
tests/test_onnx_export.py::test_onnx_matches_python_scores                                PASSED
tests/test_onnx_export.py::test_probabilities_output_is_a_plain_tensor                    PASSED
tests/test_onnx_export.py::test_batching_is_equivalent_to_single_row                      PASSED

============================== 30 passed in 12.78s ==============================
```

```
$ ./gradlew :services:common-avro:test

SchemaRoundTripTest > RawTransaction survives a binary round trip, nulls inside maps included PASSED
SchemaRoundTripTest > ScoredTransaction carries a null score when DEGRADED                    PASSED
SchemaRoundTripTest > LedgerEvent carries balanced double-entry lines                         PASSED
SchemaRoundTripTest > Strings generate as java.lang.String, not Avro Utf8                     PASSED
SchemaRoundTripTest > timestamp-millis maps to java.time.Instant                              PASSED

BUILD SUCCESSFUL
```

### What each group actually guards

| Group | Tests | Guards against |
|---|---|---|
| `TestCanonicalKey` | 5 | pandas reads `card1` as float64 (the column has NaN), so a naive `str()` yields `"1234.0"` at fit time and `"1234"` at serving time — silently routing **every** lookup to the UNSEEN bucket while the model returns plausible-looking garbage |
| `TestSpec` | 5 | The spec surviving the JSON round trip intact — it is the only thing Java reads |
| `TestTransform` | 6 | Shape/dtype; **no NaN or inf ever reaching the model**; a thin record still scoring; batch size not changing scores (else offline metrics describe a different system than the one serving) |
| `TestLeakage` | 3 | Fitted state moving when data it wasn't fitted on changes; the label becoming a feature source; an unseen category crashing instead of falling back |
| `TestOps` | 6 | Each individual transform — including that hour 23 and hour 00 are adjacent in the cyclical encoding |
| `test_onnx_export` | 5 | That onnxmltools can convert this XGBoost version at all; that conversion doesn't change the model; that the output stays a plain `[N,2]` tensor rather than a ZipMap (which would defeat batching) |
| `SchemaRoundTripTest` | 5 | The Avro wire format — including that a `null` *inside* a nullable-union map survives as present-but-null rather than vanishing, and that `DEGRADED` can carry a null score (the pipeline must never drop a transaction because the model is unhealthy) |

### Test suites still to be written

| Suite | Phase | Purpose |
|---|---|---|
| `ParityTest` (Java) | 3 | **Build-failing.** Java feature assembly + ONNX vs. `expected_scores.csv`, tolerance 1e-5 |
| `ArchitectureTest` (ArchUnit) | 3 | No reference to `labelIsFraud` from the scoring package |
| Ledger idempotency (Testcontainers) | 4 | Duplicate `transaction_id` → suppressed, not double-posted |
| Double-entry invariant | 4 | Deferred constraint trigger fires at COMMIT |
| Outbox relay | 4 | `FOR UPDATE SKIP LOCKED`, at-least-once, drains after failure |
| Reconciliation | 5 | `/reconcile` returns `mismatches: 0` |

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
│   ├── fraud-scoring-service/    :8082    ⬜ in-process ONNX, circuit breaker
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
