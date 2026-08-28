#!/usr/bin/env bash
# CE-04 -- Freeze Postgres for 30 seconds.
#
# `docker pause` rather than `stop`: pause suspends the process without closing
# its sockets, so the ledger's connections hang rather than being refused. That
# is a far more realistic failure -- a database under lock contention or a long
# checkpoint behaves this way, and hung connections are harder to handle
# correctly than refused ones.
#
# HYPOTHESIS: the ledger blocks, consumer lag builds, and on resume everything
# drains with no corruption and no dead letters.
#
# PASS: no DLQ growth, lag drains fully, reconciliation still 100%.
source "$(dirname "$0")/_common.sh"
cd "$(dirname "$0")/../.." || exit 1
require_stack

banner "CE-04: freeze Postgres for 30s"
dlt_before=$(promq 'sum(tip_dlt_messages_total)')
info "DLT messages before: ${dlt_before:-0}"

annotate "CE-04 pause postgres" "ce-04"
docker pause tip-postgres >/dev/null 2>&1
info "paused; letting lag build for 30s..."
sleep 30
docker unpause tip-postgres >/dev/null 2>&1
info "resumed"

drain=$(wait_for_lag_drain 10 300)

banner "CE-04 result"
if [ "$drain" -ge 0 ]; then ok "lag drained in ${drain}s"; else bad "lag did not drain within 300s"; fi

dlt_after=$(promq 'sum(tip_dlt_messages_total)')
if [ "${dlt_after:-0}" = "${dlt_before:-0}" ]; then
    ok "no new dead letters (${dlt_after:-0}) -- a blocked database is retryable, not poison"
else
    bad "DLT grew from ${dlt_before:-0} to ${dlt_after:-0}; a transient DB outage should not dead-letter"
fi

recon=$(curl -sf http://localhost:8084/reconcile 2>/dev/null | grep -oP '"mismatches":\K[0-9]+')
if [ "${recon:-1}" = "0" ]; then ok "reconciliation clean (0 mismatches)"; else bad "reconciliation found ${recon} mismatches"; fi
assert_ledger_intact
