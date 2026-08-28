# Load test results

**Status: not yet measured.** Every cell below stays blank until a run produces it.

That is a deliberate policy, not an oversight. A results table populated with
plausible-looking estimates is worse than an empty one: it invites a reader to
trust numbers nobody measured, and the first interviewer to ask "how did you get
that?" finds out. Blank cells are honest and take thirty seconds to fill once the
runs happen.

## Results

| Metric | Value | Conditions |
|---|---|---|
| Sustained throughput | — msg/s | LT-02, `full` profile, 6 partitions, 1 scoring replica |
| Breakpoint | — msg/s | LT-03, lag-growth definition below |
| e2e p50 / p95 / p99 | — / — / — ms | at sustained rate |
| Inference p50 (in-process) | — ms | batch size — |
| Inference p99 (in-process) | — ms | batch size — |
| Feature assembly p99 | — ms | |
| Ledger commit p99 | — ms | |
| Consumer lag recovery | — s | after CE-01, from — peak lag |
| Spike time-to-drain | — s | LT-04, 10× baseline for 60 s |
| Soak heap drift | — % | LT-05, 2 h at 60% of breakpoint |
| Scale-out gain (1 → 3 replicas) | — % | LT-06 |
| Rebalance pause | — s | LT-06, during scale-out |
| HTTP + Avro overhead | — ms | `/ingest` path vs `kafka-producer-perf-test` direct |

Hardware: — · Commit: — · Date: —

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
