#!/usr/bin/env bash
# CE-08 -- Network partition. 30% packet loss between producer and broker.
#
# THE ONE TO LEAD WITH.
#
# Anyone can say "I enabled enable.idempotence=true". Very few can say "I induced
# 30% packet loss, forced the producer to retry constantly, and measured that
# duplicates downstream were still zero."
#
# HYPOTHESIS: the idempotent producer retries the lost sends. Each retry carries
# the same producer id and sequence number, so the broker recognises and discards
# the redundant copies. Nothing duplicates downstream.
#
# Without idempotence, this is precisely how duplicates are created: the producer
# cannot tell "the write failed" from "the ack was lost", so it retries a write
# that already succeeded.
#
# PASS: ZERO duplicate ledger entries despite visible retries.
source "$(dirname "$0")/_common.sh"
cd "$(dirname "$0")/../.." || exit 1
require_stack

banner "CE-08: 30% packet loss between producer and broker"

before_entries=$(sqlq "SELECT count(*) FROM journal_entries")
before_distinct=$(sqlq "SELECT count(DISTINCT transaction_id) FROM journal_entries")
info "entries: ${before_entries:-0}, distinct transaction ids: ${before_distinct:-0}"

annotate "CE-08 30% packet loss injected" "ce-08"
info "applying netem loss for 45s (pumba)..."

# Pumba manipulates the container's traffic-control rules from outside, so this
# is genuine packet loss on the wire rather than an application-level simulation.
# The doubled leading slash on the socket path is required on Docker Desktop for
# Windows; without it MSYS mangles the path and pumba reports what looks like a
# daemon error.
docker run --rm -d --name tip-pumba-ce08 \
    -v //var/run/docker.sock:/var/run/docker.sock \
    gaiaadm/pumba:0.10.1 \
    netem --duration 45s --tc-image gaiadocker/iproute2 \
    loss --percent 30 tip-replay-producer >/dev/null 2>&1

if [ $? -ne 0 ]; then
    bad "could not start pumba; is the Docker socket mounted correctly?"
    exit 1
fi

info "loss active; observing for 60s..."
sleep 60

banner "CE-08 result"

after_entries=$(sqlq "SELECT count(*) FROM journal_entries")
after_distinct=$(sqlq "SELECT count(DISTINCT transaction_id) FROM journal_entries")
info "entries: ${after_entries:-0}, distinct transaction ids: ${after_distinct:-0}"

# The headline assertion. If retries had produced duplicates, entries would
# exceed distinct ids.
if [ "${after_entries:-0}" = "${after_distinct:-0}" ]; then
    ok "ZERO duplicates -- ${after_entries} entries for ${after_distinct} distinct ids, despite 30% packet loss"
else
    dupes=$(( after_entries - after_distinct ))
    bad "${dupes} duplicate entries; idempotence did not hold"
fi

errors=$(promq 'sum(tip_produce_errors_total)')
info "cumulative produce errors: ${errors:-0} (retries are expected here; that is the point)"

drain=$(wait_for_lag_drain 10 300)
if [ "$drain" -ge 0 ]; then ok "lag drained in ${drain}s"; else bad "lag did not drain within 300s"; fi

assert_ledger_intact

banner "What this demonstrates"
cat <<'NOTE'
  Packet loss forced the producer to retry sends whose acknowledgements were
  lost. Without enable.idempotence=true, the producer cannot distinguish "the
  write failed" from "the ack was lost", so it retries writes that already
  succeeded -- and every one of those becomes a duplicate downstream.

  With idempotence, each retry carries the same producer id and sequence number,
  and the broker discards the redundant copies. The count above is the evidence.
NOTE
