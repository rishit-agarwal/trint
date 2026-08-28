#!/usr/bin/env bash
# CE-02 -- Kill the ledger consumer mid-transaction.
#
# HYPOTHESIS: SIGKILL during a database transaction rolls it back. The offset was
# never acked -- acknowledgment happens only AFTER commit -- so the message is
# redelivered. Either the entry committed and the redelivery hits the unique
# constraint, or it did not and the redelivery does the work. Both are correct.
#
# PASS: zero double-postings; duplicates_suppressed may be > 0 (that is the
#       mechanism working, not a defect); balances correct.
source "$(dirname "$0")/_common.sh"
cd "$(dirname "$0")/../.." || exit 1
require_stack

banner "CE-02: kill ledger-service mid-transaction"
before=$(sqlq "SELECT count(*) FROM journal_entries")
suppressed_before=$(promq 'sum(tip_ledger_duplicates_suppressed_total)')
info "entries before: ${before}, suppressed before: ${suppressed_before:-0}"

annotate "CE-02 SIGKILL ledger-service" "ce-02"
docker kill -s SIGKILL tip-ledger >/dev/null 2>&1
sleep 2
docker start tip-ledger >/dev/null 2>&1

info "waiting for recovery..."
drain=$(wait_for_lag_drain 10 300)

banner "CE-02 result"
if [ "$drain" -ge 0 ]; then ok "lag drained in ${drain}s"; else bad "lag did not drain within 300s"; fi

dupes=$(sqlq "SELECT count(*) FROM (SELECT transaction_id FROM journal_entries GROUP BY transaction_id HAVING count(*)>1) q")
if [ "${dupes:-1}" = "0" ]; then
    ok "zero double-postings"
else
    bad "${dupes} transaction ids posted more than once"
fi

suppressed_after=$(promq 'sum(tip_ledger_duplicates_suppressed_total)')
info "duplicates suppressed after: ${suppressed_after:-0} (a non-zero value here is the constraint doing its job)"
assert_ledger_intact
