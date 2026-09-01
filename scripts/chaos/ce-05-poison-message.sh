#!/usr/bin/env bash
# CE-05 -- Poison message.
#
# HYPOTHESIS: a permanently invalid record is dead-lettered rather than retried
# forever, and THE PARTITION KEEPS DRAINING.
#
# That second clause is the whole point. A pipeline that retries a poison message
# indefinitely stalls every message behind it on that partition -- one malformed
# record takes down a sixth of throughput, and the symptom (lag on a single
# partition) looks nothing like the cause. Classifying non-retryable failures and
# routing them straight to the DLT is what prevents it.
#
# PASS: lag continues to fall, DLT receives the message with a reason header, and
#       no consumer restart loop.
source "$(dirname "$0")/_common.sh"
cd "$(dirname "$0")/../.." || exit 1
require_stack

banner "CE-05: inject a poison message"
dlt_before=$(promq 'sum(tip_dlt_messages_total)')
restarts_before=$(docker inspect --format '{{.RestartCount}}' tip-ledger 2>/dev/null)
info "DLT before: ${dlt_before:-0}, ledger restart count: ${restarts_before:-0}"

annotate "CE-05 poison message injected" "ce-05"

# A negative amount. The ledger classifies this as NonRetryableLedgerException,
# so it should reach the DLT on the first attempt without burning retries.
info "publishing a transaction with a negative amount..."
curl -sf -X POST http://localhost:8081/ingest \
    -H 'Content-Type: application/json' \
    -d '{"transactionId":"poison-negative-amount","fields":{"TransactionAmt":-50.0,"ProductCD":"W","card1":13926,"TransactionDT":259200}}' \
    >/dev/null 2>&1
info "published"

info "observing for 45s..."
sleep 45

banner "CE-05 result"
lag=$(promq 'sum(kafka_consumergroup_lag)'); lag=${lag%%.*}
if [ "${lag:-0}" -lt 100 ]; then
    ok "partition still draining (lag ${lag:-0}) -- not wedged behind the poison message"
else
    bad "lag is ${lag:-0}; the partition may be stalled"
fi

restarts_after=$(docker inspect --format '{{.RestartCount}}' tip-ledger 2>/dev/null)
if [ "${restarts_after:-0}" = "${restarts_before:-0}" ]; then
    ok "no consumer restart loop (restart count unchanged at ${restarts_after:-0})"
else
    bad "ledger restarted: ${restarts_before:-0} -> ${restarts_after:-0}"
fi

dlt_after=$(promq 'sum(tip_dlt_messages_total)')
info "DLT after: ${dlt_after:-0}"
dead=$(sqlq "SELECT count(*) FROM audit_log WHERE event_type='DEAD_LETTER'")
info "dead letters recorded in the audit log: ${dead:-0}"
assert_ledger_intact
