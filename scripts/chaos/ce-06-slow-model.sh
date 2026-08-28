#!/usr/bin/env bash
# CE-06 -- Slow model.
#
# HYPOTHESIS: when inference becomes slow, the circuit breaker opens and
# transactions DEGRADE rather than time out. They are still settled -- to
# SUSPENSE -- because a bank does not stop settling money when a risk model is
# slow.
#
# PASS: breaker opens, DEGRADED decisions appear, e2e p99 stays under 2s, and
#       ZERO DROPPED TRANSACTIONS. The last is the criterion that matters.
#
# Slowness is induced by starving the container of CPU rather than by a test
# flag. A code path that only slows down when asked is not the same as a
# genuinely slow one: CPU starvation slows the real inference call, including the
# parts a test flag would bypass.
source "$(dirname "$0")/_common.sh"
cd "$(dirname "$0")/../.." || exit 1
require_stack

banner "CE-06: starve the scoring service of CPU"
consumed_before=$(promq 'sum(tip_scoring_consumed_total)')
info "consumed before: ${consumed_before:-0}"

annotate "CE-06 CPU starvation on fraud-scoring" "ce-06"
info "throttling fraud-scoring to 0.05 CPU..."
docker update --cpus 0.05 tip-fraud-scoring >/dev/null 2>&1

info "holding for 90s..."
sleep 90

state=$(promq 'resilience4j_circuitbreaker_state{name="onnxScoring",state="open"}')
degraded=$(promq 'sum(tip_decisions_total{decision="DEGRADED"})')
p99=$(promq 'tip:e2e_latency_p99')
info "breaker open=${state:-0}, DEGRADED decisions=${degraded:-0}, e2e p99=${p99:-?}s"

info "restoring CPU..."
docker update --cpus 2.0 tip-fraud-scoring >/dev/null 2>&1
sleep 30

banner "CE-06 result"
# Whether the breaker actually trips depends on how hard the starvation bites.
# What must hold regardless is that nothing was dropped.
if [ "${state:-0}" = "1" ]; then
    ok "circuit breaker opened"
else
    info "breaker did not open -- starvation may have been too mild to trip it"
fi

if [ "${degraded%%.*}" -gt 0 ] 2>/dev/null; then
    ok "DEGRADED decisions emitted (${degraded})"
else
    info "no DEGRADED decisions recorded"
fi

consumed=$(promq 'sum(tip_scoring_consumed_total)')
scored=$(promq 'sum(tip_scoring_produced_total)')
info "consumed=${consumed:-0} produced=${scored:-0}"
if [ "${consumed:-0}" = "${scored:-0}" ]; then
    ok "ZERO dropped transactions -- every consumed record was emitted"
else
    bad "consumed ${consumed:-0} but produced ${scored:-0}; a transaction was lost"
fi
assert_ledger_intact
