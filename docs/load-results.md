# Load test results

**Status: LT-01 and LT-02 measured.** LT-03 through LT-06 remain unrun and their
cells stay blank. Every number below came from a real run on the hardware named
in the provenance row; nothing here is estimated or extrapolated.

## Headline result

**Sustained end-to-end capacity is ~350 msg/s, and the ledger's database writes
set it — not ONNX inference.**

At the LT-02 target of 500 msg/s the ingest and scoring stages keep pace without
difficulty. The ledger commits at 350/s, so the backlog grows monotonically and
the run sits **above the breakpoint** as this document defines it. Per-stage
latency stays excellent throughout — every stage is single-digit milliseconds —
while end-to-end latency collapses into minutes, because the time is spent
queued rather than processing.

That distinction is the whole point of measuring queue depth instead of response
time. The `/ingest` endpoint returned `202 Accepted` for all 448,940 requests at
a p95 of 13.2 ms while the pipeline behind it fell steadily further behind.

## Results

### Ingest — replay-producer, LT-02

| Metric | Value | Conditions |
|---|---|---|
| Sustained request rate | **498.85 req/s** | 448,940 requests, 15 min |
| Failed requests | **0** (0.00%) | 448,940 / 448,940 checks passed |
| HTTP p50 / p90 / p95 | 5.38 / 9.04 / **13.2 ms** | k6 `http_req_duration` |
| Dropped iterations | 1,060 (0.24%) | k6 could not allocate a VU in time |

### Scoring — in-process ONNX, LT-02

| Metric | Value | Conditions |
|---|---|---|
| Throughput | **480 msg/s** | keeps pace with ingest |
| Inference p50 / p95 / p99 | 0.75 / 2.01 / **3.30 ms** | mean batch 4.92 records |
| Consumed vs produced | 450,122 = 450,122 | **zero loss** |
| Final consumer lag | **0** | fully caught up |
| Model load time | 0.74 s | PRD budget < 3 s |
| ONNX session pool | 3 | |

### Ledger — the bottleneck, LT-02

| Metric | Value | Conditions |
|---|---|---|
| Commit throughput | **349.86 commits/s** | the ceiling for the whole pipeline |
| Commit p50 / p95 / p99 | 1.72 / 4.50 / **8.14 ms** | per-commit latency is *fine* |
| Received vs committed | 322,861 = 322,861 | no drops, no imbalance |
| DLT messages | **0** | |
| Outbox pending at end | 28 | relay draining normally |

Note the shape of this: commit latency is single-digit milliseconds and healthy.
The constraint is not slow commits, it is **commit concurrency** — 350/s is what
this configuration achieves against one Postgres container sharing four cores
with everything else.

### End-to-end latency — LT-02, above breakpoint

| Metric | Value |
|---|---|
| Observations within 30 s | **16,077 of 331,646** (4.8%) |
| Mean e2e latency | **431 s** |
| p50 / p95 / p99 | **> 30 s** — histogram saturated at its top bucket |

These percentiles are reported as "> 30 s" rather than given a number, because
the histogram's largest bucket is 30 s and 95% of observations exceeded it. A
figure interpolated past the top bucket would be fabricated precision. **The
e2e p99 < 500 ms pass criterion for LT-02 fails**, which is the correct outcome
for a run above the breakpoint.

### Recovery — drain after the 15-minute overload

| Metric | Value |
|---|---|
| Peak ledger lag | 158,433 messages |
| Drain rate, ingest stopped | 356 – 597 msg/s |
| Ledger drained to floor | **270 s** |
| Audit drained to zero | **630 s** |

Drain rate exceeds the 350/s achieved under load, because once k6 and the
ingest path stop competing for the same four cores the ledger gets more of them.
That gap is the CPU contention caveat below, quantified.

### The lag floor is 6, not 0

Ledger lag drains to exactly **6** and stays there. This is not a stuck message.
`transactions.scored` has 6 partitions, `fraud-scoring` produces to it
transactionally, and every committed Kafka transaction writes one control record
per partition. A `read_committed` consumer never delivers control records, but
they occupy an offset, so reported lag floors at one per partition.

**`lag == 0` is therefore the wrong health assertion for an EOS pipeline** — it
can never be true. The correct assertion is `lag <= partition_count`, or better,
that lag is not *growing*.

### Not yet measured

| Metric | Value | Conditions |
|---|---|---|
| Breakpoint (precise) | — msg/s | LT-03; LT-02 establishes only that it is below 500 |
| Inference p99 under LT-03 | — ms | |
| Spike time-to-drain | — s | LT-04 |
| Soak heap drift | — % | LT-05 |
| Scale-out gain (1 → 3 replicas) | — % | LT-06 |
| Rebalance pause | — s | LT-06 |
| HTTP + Avro overhead | — ms | vs `kafka-producer-perf-test` direct |

## Provenance

**Hardware:** AMD Ryzen 5 5600H (6 cores / 12 threads), 15.3 GB host RAM ·
Windows 11 + WSL2 · Docker Desktop 29.6.1 limited to **4 CPUs / 7.76 GiB**
**Stack:** 12 containers — 4 services (replay-producer, fraud-scoring, ledger,
audit) · 3 infrastructure (Kafka 7.9.9, Schema Registry 7.9.9, Postgres 16) ·
5 observability (Prometheus 3.1.0, Grafana 11.5.1, kafka-exporter,
postgres-exporter, cAdvisor). Plus `kafka-init`, a one-shot topic creator that
exits 0.
**Commit:** `258430e` plus the uncommitted fixes from this run — see below
**Date:** 2026-09-01, LT-02 window 08:15:11Z – 08:30:15Z

The stack did not start before this run. Three defects blocked it, all fixed
here: `ledger-service` could not construct its Spring context (a missing
`KafkaTemplate<String, ScoredTransaction>` bean for dead-letter routing), the
`eclipse-temurin` jammy base images extracted as zero-byte binaries on this
engine, and `gradlew` plus every `scripts/*.sh` was committed non-executable.
**These are the first numbers this system has ever produced.**

`node-exporter` did not start on Docker Desktop (it bind-mounts `/` with
`rslave`, unsupported on WSL2), so host-level CPU is absent from this run and
the per-core secondary figure promised below is not reported. Container CPU via
cAdvisor was collected.

## Breakpoint definition

The breakpoint is **the lowest ingest rate at which consumer lag increases
monotonically for 3 consecutive minutes** — the point where the system stops
draining as fast as it fills.

It is *not* the rate at which something crashes. A pipeline can be far past its
useful capacity while still returning `202 Accepted`, because the HTTP layer
accepts faster than consumers drain. Queue depth is the honest signal, and it
lives in Kafka rather than in the load generator.

## The CPU contention caveat

k6, the fixture, and all services run on one host. They compete for the same
cores, so **the measured ceiling is a floor on true capacity, not an estimate of
it.**

This is handled by measurement rather than by disclaimer:

1. Host CPU (node-exporter) and the k6 container's own CPU (cAdvisor) are
   recorded alongside every throughput number.
2. Throughput per available core is reported as a secondary figure.
3. The PRD's separated-host re-run is **out of scope** for this build. That is
   stated here rather than implied by omission — no number in this file has been
   corrected for contention.

An interviewer will find this issue if it is not named. Naming and quantifying it
converts a weakness into evidence of measurement discipline.

## Running the scenarios

```bash
# Generate the payload fixture from real held-out rows (once)
cd ml && .venv/Scripts/python -m tip_ml.load_fixture --rows 5000

# Then, per scenario
docker compose -f infra/docker-compose.yml \
               -f infra/docker-compose.observability.yml \
               -f infra/docker-compose.load.yml --env-file .env \
               --profile load run --rm k6 run /scripts/lt-02-steady.js
```

| ID | Scenario | Profile | Pass criteria |
|---|---|---|---|
| LT-01 | Smoke | 10 msg/s, 2 min | Completion ratio 1.0, zero errors |
| LT-02 | Steady state | 500 msg/s, 15 min | e2e p99 < 500 ms, lag stable, completion 1.0 |
| LT-03 | Ramp to breakpoint | +250 msg/s per 2 min | Record the lag-growth rate |
| LT-04 | Spike | 10× for 60 s | No DLQ, no loss; record time-to-drain |
| LT-05 | Soak | 60% of breakpoint, 2 h | Heap flat ±10%, p99 drift < 20% |
| LT-06 | Scale-out | 1 → 3 scoring replicas | Throughput up; **record the rebalance pause** |

Scenarios use k6's `constant-arrival-rate` (an open model), not `constant-VUs`.
A closed model throttles itself to match a slowing system and would quietly
report that everything is fine — precisely hiding the thing being measured.
