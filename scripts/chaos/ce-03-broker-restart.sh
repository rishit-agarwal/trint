#!/usr/bin/env bash
# CE-03 -- Broker restart, 30 seconds down.
#
# HYPOTHESIS: producers retry (retries=MAX_VALUE, idempotent), consumers
# reconnect and resume from their committed offsets. Nothing is lost.
#
# Note what this does NOT prove: durability across broker LOSS. At RF=1 there is
# one copy of the data, and acks=all only confirms it reached that one replica's
# log. A restart preserves the log; a disk failure would not. RF=3 with
# min.insync.replicas=2 is the production answer.
#
# PASS: zero lost messages, producers show retries, recovery < 60s.
source "$(dirname "$0")/_common.sh"
cd "$(dirname "$0")/../.." || exit 1
require_stack

banner "CE-03: restart the broker (30s down)"
before=$(sqlq "SELECT count(*) FROM journal_entries")
info "entries before: ${before}"

annotate "CE-03 broker restart" "ce-03"
info "stopping kafka..."
docker stop tip-kafka >/dev/null 2>&1
sleep 30
info "starting kafka..."
start=$(date +%s)
docker start tip-kafka >/dev/null 2>&1

info "waiting for broker health..."
until [ "$(docker inspect --format '{{.State.Health.Status}}' tip-kafka 2>/dev/null)" = "healthy" ]; do
    [ $(( $(date +%s) - start )) -gt 180 ] && break
    sleep 5
done
recovery=$(( $(date +%s) - start ))

banner "CE-03 result"
if [ "$recovery" -lt 60 ]; then ok "broker healthy in ${recovery}s"; else bad "recovery took ${recovery}s (> 60s)"; fi

drain=$(wait_for_lag_drain 10 300)
if [ "$drain" -ge 0 ]; then ok "lag drained in ${drain}s"; else bad "lag did not drain"; fi

errors=$(promq 'sum(tip_produce_errors_total)')
info "cumulative produce errors: ${errors:-0} (retries are expected; permanent failures are not)"
assert_ledger_intact
