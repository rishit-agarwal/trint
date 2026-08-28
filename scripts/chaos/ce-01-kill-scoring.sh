#!/usr/bin/env bash
# CE-01 -- Kill the scoring consumer mid-batch.
#
# HYPOTHESIS: SIGKILL during a batch aborts the Kafka transaction. Offsets are
# never committed, the group rebalances, the surviving/restarted consumer
# redelivers the uncommitted records, and nothing is lost or double-posted.
#
# PASS: completion ratio returns to 1.0, lag drains, ZERO duplicate ledger
#       entries (the count of journal entries must equal distinct transaction ids).
source "$(dirname "$0")/_common.sh"
cd "$(dirname "$0")/../.." || exit 1
require_stack

banner "CE-01: kill fraud-scoring mid-batch"
before_entries=$(sqlq "SELECT count(*) FROM journal_entries")
info "journal entries before: ${before_entries}"

annotate "CE-01 SIGKILL fraud-scoring" "ce-01"
info "sending SIGKILL..."
docker kill -s SIGKILL tip-fraud-scoring >/dev/null 2>&1
sleep 2

info "restarting..."
docker start tip-fraud-scoring >/dev/null 2>&1

info "waiting for lag to drain (rebalance + redelivery)..."
drain=$(wait_for_lag_drain 10 300)

banner "CE-01 result"
if [ "$drain" -ge 0 ]; then ok "lag drained in ${drain}s"; else bad "lag did not drain within 300s"; fi

dupes=$(sqlq "SELECT count(*) FROM (SELECT transaction_id FROM journal_entries GROUP BY transaction_id HAVING count(*)>1) q")
if [ "${dupes:-1}" = "0" ]; then ok "zero duplicate ledger entries"; else bad "${dupes} duplicated transaction ids"; fi

assert_ledger_intact
after_entries=$(sqlq "SELECT count(*) FROM journal_entries")
info "journal entries after: ${after_entries}"
