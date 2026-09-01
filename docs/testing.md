# Testing

**210 verified · 111 Python · 99 Java.** Zero failures, zero errors, zero skips.
Every number here was observed in a real run.

```bash
cd ml && .venv/Scripts/python -m pytest tests/ -v     # 111
./gradlew test                                        #  99
./scripts/verify-stack.sh                             # 20 topology assertions
```

The suite is organised around a single principle: **test the thing that would actually go wrong,
against the thing it will actually run on.** That rules out a couple of tempting shortcuts —
an in-memory database cannot express a deferred constraint trigger or a role privilege, and a
pre-assembled feature tensor would test ONNX Runtime rather than the feature assembler where the
bug will be.

---

## Coverage by layer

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
| **Database schema** | `MigrationSchemaTest` | 19 | **real Postgres 16** (Testcontainers) |
| **Ledger service** | `LedgerServiceIntegrationTest` | 14 | **real Postgres 16** |
| **Audit & reconciliation** | `AuditServiceTest` | 17 | **real Postgres 16** (Testcontainers) |
| Deployed topology | `verify-stack.sh` | 20 | the running compose stack |

---

## What each suite is actually defending

### `test_artifacts.py` — the cross-language contract

Everything else tests code. This tests the **files** — the ones Java will load. They are the
interface between two languages and nothing else checks they agree with each other.

The important one reproduces the parity fixture end to end: raw JSON fields → Python feature
assembler → ONNX → compare against the committed `expected_scores.csv`. If that fails, the Java
gate in Phase 3 would be chasing a fixture that was wrong to begin with, and the failure would be
blamed on the Java implementation.

Also asserts the fixture is byte-clean for a JVM reader: no `NaN` or `Infinity` (invalid JSON that
Python's `json` module emits happily), no carriage returns, positional alignment between rows and
scores, and every source column present explicitly rather than omitted-meaning-null.

### `ParityTest` — the build-failing gate

Without this, "the model is served in-process" is an unverified claim. With it, the claim is
measured:

```
[parity] rows=10000  max|java-python|=8.941e-08  tolerance=1e-05  model=xgb-thin-20260828-6d23e07
```

**112x inside tolerance**, and **zero decision disagreements** — no transaction lands in a
different band in Java than it did in Python, which is the property that actually protects a
ledger posting.

The fixture holds raw source fields, not a pre-assembled tensor. Handing Java a finished feature
matrix would test ONNX Runtime, and ONNX Runtime is not where the bug will be. The bug will be a
frequency-table key formatting as `"1234.0"` in one language and `"1234"` in the other, routing
every lookup to the UNSEEN bucket while the model returns entirely plausible scores.

### `ArchitectureTest` — a guard proven to fire

The label-leakage rule is only worth anything if it actually fails. It was verified by writing a
class that reads `getLabelIsFraud()` and confirming the build broke:

```
Rule 'no classes should call method where target name matching '.*[lL]abelIsFraud.*'' was violated (1 times)
BUILD FAILED
```

The probe was then deleted. A rule that has never failed may be passing vacuously — checking
costs two minutes and converts an assumption into evidence.

### `MigrationSchemaTest` — real Postgres, not a stand-in

Testcontainers spins up actual Postgres 16. The two properties that matter most —
`DEFERRABLE INITIALLY DEFERRED` and role privileges — **do not exist in H2 or any in-memory
substitute.** Testing against one would let the suite pass while the real invariants went
unverified, which is worse than no test at all.

| Group | Guards |
|---|---|
| Migrations | Tables created, system accounts seeded, Flyway re-run is a no-op, outbox partial index exists |
| Double-entry | Balanced commits · **deferred trigger permits mid-transaction imbalance** · unbalanced aborts leaving nothing · single-sided aborts · multi-line balances in aggregate · zero/negative amounts rejected · invalid direction rejected |
| Idempotency | Duplicate `transaction_id` rejected · `processed_messages` dedupes on `(topic, partition, offset)` |
| Outbox | **Rolls back atomically with the entry** · relay's `FOR UPDATE SKIP LOCKED` query works |
| Append-only | INSERT allowed · UPDATE/DELETE/TRUNCATE denied · audit can read the ledger but never write it |
| AC-05 | Every entry balances, exactly two lines per entry |

The one worth singling out: *the deferred trigger permits a mid-transaction imbalance.* After the
debit and before the credit, debits=6850 and credits=0. An immediate trigger would fire there and
reject **every correct two-line entry ever written**. That test is what proves the trigger is
deferred rather than merely present.

### `verify-stack.sh` — deployed topology

Unit tests verify code and schema; this verifies what is actually running. Topic drift is silent:
an auto-created topic with one partition still works, it just caps consumer parallelism at one,
and nothing fails until you try to scale.

Asserts container health, `kafka-init` exit 0, every topic's partition count and retention against
`topics.yaml`, that **no unexpected topics exist**, Schema Registry on `BACKWARD`, and
`auto.create.topics.enable=false`.

---

## Bugs the suite has already caught

Written down because each one was a real defect found by a test rather than by luck.

| # | Found by | Defect |
|---|---|---|
| 1 | `test_onnx_export.py` | `convert_xgboost` takes no `options` kwarg — the zipmap call would have failed at pipeline runtime, after training was already paid for |
| 2 | `SchemaRoundTripTest` | **Avro 1.12 added a class-security validator.** `SpecificDatumReader` refuses untrusted packages. This bites at *runtime* too — `KafkaAvroDeserializer` hits the same check — so every service image needs `org.apache.avro.SERIALIZABLE_PACKAGES` |
| 3 | `test_evaluate.py` (writing it) | `recall_at_precision` masked with `recall * ok`; if every qualifying point had recall 0 it returned index 0, **reporting a recall at a precision below the one requested** |
| 4 | `test_threshold.py` | `threshold.select()` silently returned thresholds from a split with **zero fraud labels** — numbers that drive ledger postings, derived from nothing. Now refuses |
| 5 | `verify-stack.sh` work | `KAFKA_LISTENERS: INTERNAL://kafka:9093` binds only that interface, so `localhost` was unreachable inside the container. Healthcheck failed forever while **Kafka logged no errors and worked perfectly** |
| 6 | `test_artifacts.py` | Exact rank equality between float32 (ONNX) and float64 (Python) is unachievable — 6 inversions in 10,000, largest 1.8e-07. The assertion now tests what matters: no inversion exceeding the parity tolerance |
| 7 | ArchUnit probe | Confirmed the label-leakage rule fires on a real violation rather than passing vacuously |
| 8 | `AuditServiceTest` (first execution) | **`AuditService` could not dedupe by `event_id` at all.** Both append paths caught `DuplicateKeyException` and called `markProcessed` from inside the catch — but in PostgreSQL a unique violation aborts the transaction, so every statement after the failed INSERT raises `25P02`. The recovery path was unreachable by construction |
| 9 | `AuditServiceTest` (first execution) | The test's own `seedEntry` helper wrote the DEBIT and CREDIT lines as separate autocommit statements, so the deferred balance trigger fired on the DEBIT alone. The constraint caught the harness that was seeding around it |

| 10 | Stack bring-up | **`ledger-service` could never start.** `ledgerErrorHandler` requires a `KafkaTemplate<String, ScoredTransaction>` for dead-letter routing; the config defined only `KafkaTemplate<String, LedgerEvent>` for the outbox relay. Spring resolves `KafkaTemplate` injection points by generic parameter, so nothing satisfied it and context refresh failed |
| 11 | Linux/CI portability | `gradlew` and all 12 `scripts/*.sh` were committed mode `100644`. Windows and Git Bash ignore the mode, so every documented command was broken on Linux and macOS clones — and on any CI runner |

### On #8, which is the one that matters

The other entries are tooling faults, harness faults, or a rule verified against a probe. #8 was a
live defect on a documented failure path.

`audit_log.event_id UNIQUE` exists for one scenario, named in `AuditService`'s own Javadoc: the
outbox relay republishes after crashing between the Kafka send and the `published_at` update, so
the same `eventId` arrives at a **new** offset. The offset-keyed dedupe cannot catch it — that is
precisely why the second mechanism exists.

When that happened, the INSERT raised a unique violation, the catch block ran `markProcessed`
against an already-aborted transaction, and the exception propagated out of the consumer. The
offset was never marked. Kafka redelivered the same record, forever: **an infinite poison-pill loop
on the exact path the audit service exists to handle.**

Three properties made it durable. It is invisible to review — the catch block reads as obviously
correct. It is invisible to any database that permits continuing after a statement error, so an
in-memory substitute would have shown green. And it only fires on a redelivery, which does not
happen on a healthy run. It needed real PostgreSQL *and* a test that deliberately republishes a
recorded event at a new offset. The fix pushes the conflict into the database — `ON CONFLICT
(event_id) DO NOTHING`, then branch on the affected row count — so the transaction is never
aborted and the offset is marked on both paths.

The uncomfortable part is worth stating plainly: this suite sat written-but-unrun because the
development machine could not spare the memory for Docker. The bug was committed, documented, and
described in prose as working. Nothing but executing the tests would have found it.

---

## Deliberate non-assertions

Places where the obvious strict assertion is wrong, and why.

**Rank equality is not asserted exactly.** ONNX Runtime returns float32, the Python model float64.
Demanding identical `argsort` asserts that two precisions round identically, which neither runtime
offers. The suite instead asserts no inversion exceeds the parity tolerance — because the decision
bands sit orders of magnitude further apart than that, so a sub-tolerance inversion cannot change
a posting. Spearman ρ is checked separately (> 0.999999; observed 0.9999999997).

**Thin-but-nonempty positive counts warn rather than fail.** Zero positives is refused outright;
fewer than 30 is a judgement call the caller should make, so it logs loudly and proceeds.

**Artifact tests skip cleanly when artifacts are absent**, so a fresh clone that has not run the
pipeline still gets a green suite rather than a wall of misleading failures.

---

## Still to be written

| Suite | Phase | Purpose |
|---|---|---|
| Ledger consumer integration | 4 | Duplicate suppression, retry/DLT routing, outbox relay drain |
| Reconciliation | 5 | `/reconcile` returns `mismatches: 0` |
| Chaos (CE-01…CE-08) | 8 | Each with a hypothesis and pass criterion |
