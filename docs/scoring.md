# Fraud scoring service

Consumes `transactions.raw`, scores in-process via ONNX Runtime, produces `transactions.scored`.

The design goal is narrow and specific: **make a feature-order bug impossible to ship silently.**
A silent column reorder produces a model that runs fine, returns plausible probabilities, and
scores garbage — no exception, no log line, no failing health check. Everything below is arranged
so that failure cannot happen quietly.

---

## The contract

```
feature_spec.json  ──▶  FeatureSpec  ──▶  FeatureAssembler  ──▶  OnnxScorer  ──▶  Decision
      │                                          │                    │
      │                                    11 closed-set ops     model.onnx
      └── ordered features · encoders · thresholds · ONNX I/O names
```

**Feature order comes from the spec and nowhere else.** It is never hardcoded in Java. The ONNX
graph contains the **model only** — no preprocessing — which is what lets the parity gate catch an
assembly bug instead of burying it inside an opaque blob.

`FeatureSpec` validates at load rather than trusting: declared feature count matches the list,
every referenced encoder exists, every op has its required sources, names are unique, and the
decision bands do not invert. `OnnxScorer` additionally refuses to start if the graph's input
width disagrees with the spec — that combination means the model and spec came from different
training runs, and scoring would be meaningless.

### The parity gate

```
[parity] rows=10000  max|java-python|=8.941e-08  tolerance=1e-05  model=xgb-thin-20260828-6d23e07
```

**112× inside tolerance, zero decision disagreements.** Build-failing. See
[docs/testing.md](testing.md) for why the fixture holds raw source fields rather than a
pre-assembled tensor.

### Canonical keys — the highest-probability bug

pandas reads `card1` as float64 because the column contains NaN. A naive `str()` therefore yields
`"1234.0"` at training time while Java's Avro map yields `"1234"` at serving time. Every frequency
lookup then misses, silently falls to the UNSEEN bucket, and the model keeps returning entirely
plausible scores.

`CanonicalKey` isolates the rules: null/NaN → `__NULL__`, integral numeric → integer form,
otherwise trimmed and lowercased.

**Verified before shipping:** every encoder key in the spec is an integer string, a lowercase
string, or `__NULL__` — **zero fractional keys**. That matters because Python renders fractional
floats with `repr()`, whose output Java cannot reproduce in general (`repr(1e16)` → `'1e+16'` vs
`Double.toString` → `"1.0E16"`). Since no such keys exist, both languages miss identically and
fall to the same fill. The fractional branch exists so that agreement is by construction rather
than by luck.

---

## Never drop a transaction

A bank does not stop settling money because a risk model is slow. When inference fails — a
crashed session, an open circuit breaker, a full bulkhead — every transaction in the batch is
**still emitted**, with `riskScore=null` and `decision=DEGRADED`, which the ledger posts to
SUSPENSE.

`null`, not `0.0`. Zero would read as "very low risk" and auto-approve. Null says *unknown*.

| Guard | Setting | Purpose |
|---|---|---|
| Circuit breaker | 50% failure or slow-call rate, 2 s slow threshold, 10 s open | Stops a slow model consuming the latency budget |
| Bulkhead | 3 concurrent, 2 s max wait | Caps concurrent inference so a spike cannot exhaust the JVM |
| Session pool | 3, matched to listener concurrency | Each consumer thread gets its own session, no allocator contention |

The listener enforces the size contract explicitly — if scoring returns fewer results than inputs
it throws rather than committing, because a short return would silently lose messages.

---

## The label never enters this service

`labelIsFraud` is carried on `RawTransaction` for offline evaluation. The scoring service **does
not propagate it** — the field is left null on `ScoredTransaction`.

This was not the original design. An earlier version copied it through, and `ArchitectureTest`
rejected the build:

```
Rule 'no classes should call method where target name matching '.*[lL]abelIsFraud.*'' was violated (2 times):
  ScoringService.toScored calls RawTransaction.getLabelIsFraud()
```

The rule was right. Merely touching the accessor puts the scoring path one character away from
using ground truth, and a model that reads the answer produces spectacular offline metrics while
nothing fails. Offline evaluation does not need the label on the wire: it joins predictions back
to ground truth on `transactionId` against the held-out split, which is already on disk. Nothing
is lost, and the guarantee becomes structural rather than a matter of discipline.

---

## Exactly-once, and why only here

This service is a **consume→produce** stage, so it gets genuine Kafka EOS: a transactional
producer, offsets committed inside the same transaction, and `isolation.level=read_committed`
downstream so the ledger never acts on the output of an aborted batch.

The ledger, by contrast, produces nothing on its happy path — its output is a database write — so
it uses the transactional outbox instead. **EOS covers consume→produce inside the cluster; the
outbox covers the DB→Kafka boundary EOS cannot reach.** Different failure domains, different
mechanisms. Applying both to the same hop would be redundant.

---

## Batching

The listener takes a whole poll (`max.poll.records=200`) and assembles one `[batch, 47]` tensor
rather than calling inference once per record. Per-call overhead is a meaningful share of total
latency at this model size.

Batched and per-record scoring are asserted to produce **identical** scores. If they diverged, the
measured latency and the measured decisions would come from different systems.

---

## Verified end to end

A real transaction through the running stack, 2026-08-28:

```
produced → transactions.raw → fraud-scoring-service → transactions.scored

{"transactionId":"tx-smoke-1","riskScore":{"double":0.03173828125},
 "decision":"APPROVE","modelVersion":"xgb-thin-20260828-6d23e07",
 "scoringLatencyMicros":9380,"labelIsFraud":null}
```

```
tip_scoring_consumed_total  1.0
tip_scoring_produced_total  1.0
tip_decisions_total{decision="APPROVE"}  1.0
tip_model_load_seconds  0.485          (PRD budget: < 3 s)
tip_onnx_session_pool_size  3
resilience4j_circuitbreaker_state{name="onnxScoring",state="closed"}  1.0
consumer group lag: 0
```

Note `labelIsFraud` is null in the output, confirming the label does not transit the service.

**These timings are not a latency measurement.** They are a single cold call including JIT warmup:
feature assembly 1.55 ms, inference 4.65 ms, total 15 ms. The PRD's serving targets (inference p50
< 2 ms, p99 < 10 ms, assembly p99 < 3 ms) require sustained load, and those numbers belong to
Phase 7. They stay blank until measured.

---

## Configuration

| Property | Default | Notes |
|---|---|---|
| `tip.scoring.model-path` | `/models/model.onnx` | Mounted read-only — swapping a model is a volume change and a restart, not a rebuild |
| `tip.scoring.spec-path` | `/models/feature_spec.json` | |
| `tip.scoring.session-pool-size` | 3 | Match to listener concurrency |
| `tip.scoring.allow-synthetic-model` | `false` | The service **refuses to start** on synthetic artefacts unless set. A synthetic model scores plausibly and means nothing |

### Two runtime requirements that bite silently

- **`org.apache.avro.SERIALIZABLE_PACKAGES=com.tip.avro`.** Avro 1.12 added a class-security
  validator; `KafkaAvroDeserializer` with `specific.avro.reader=true` hits it on the first message
  and crash-loops with an exception that names security rather than configuration. Set in both the
  Dockerfile and `main()` so a locally-run jar behaves like the image.
- **Jammy, not Alpine.** ONNX Runtime's native library links glibc; musl fails at runtime rather
  than at build time.
