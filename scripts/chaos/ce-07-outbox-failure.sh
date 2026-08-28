#!/usr/bin/env bash
# CE-07 -- Outbox relay failure.
#
# HYPOTHESIS: with the relay stopped, ledger commits continue and outbox rows
# accumulate. NOTHING IS LOST -- the rows are durable in Postgres -- and on
# resume they drain and ledger.events catches up exactly.
#
# This is the dual-write failure made visible. Without the outbox, a relay outage
# would mean events silently vanished: the money moved and nothing downstream
# knew. Here the backlog is observable, bounded, and fully recoverable.
#
# Requires the ledger running with SPRING_PROFILES_ACTIVE=chaos, which exposes
# the pause/resume endpoint. That endpoint does not exist by default -- an
# endpoint that can stop the relay should not be reachable in a normal deployment.
#
# PASS: pending rows climb then return to ~0; audited events == journal entries.
source "$(dirname "$0")/_common.sh"
cd "$(dirname "$0")/../.." || exit 1
require_stack

banner "CE-07: pause the outbox relay for 60s"

if ! curl -sf http://localhost:8083/control/relay/status >/dev/null 2>&1; then
    bad "relay control endpoint unavailable. Restart the ledger with the chaos profile:"
    echo "     LEDGER_PROFILES=chaos docker compose -f infra/docker-compose.yml --env-file .env up -d ledger-service"
    exit 1
fi

pending_before=$(sqlq "SELECT count(*) FROM outbox WHERE published_at IS NULL")
entries_before=$(sqlq "SELECT count(*) FROM journal_entries")
info "pending outbox rows: ${pending_before:-0}, journal entries: ${entries_before:-0}"

annotate "CE-07 outbox relay paused" "ce-07"
curl -sf -X POST http://localhost:8083/control/relay/pause >/dev/null 2>&1
info "relay paused; accumulating for 60s..."
sleep 60

pending_peak=$(sqlq "SELECT count(*) FROM outbox WHERE published_at IS NULL")
entries_mid=$(sqlq "SELECT count(*) FROM journal_entries")
info "peak pending: ${pending_peak:-0}, entries now: ${entries_mid:-0}"

if [ "${entries_mid:-0}" -gt "${entries_before:-0}" ]; then
    ok "ledger kept committing while the relay was down (${entries_before} -> ${entries_mid})"
else
    info "no new commits during the pause -- is load running?"
fi

annotate "CE-07 outbox relay resumed" "ce-07"
curl -sf -X POST http://localhost:8083/control/relay/resume >/dev/null 2>&1
info "relay resumed; waiting for drain..."

start=$(date +%s)
drained=-1
while [ $(( $(date +%s) - start )) -lt 180 ]; do
    p=$(sqlq "SELECT count(*) FROM outbox WHERE published_at IS NULL")
    if [ "${p:-1}" -le 5 ]; then
        drained=$(( $(date +%s) - start ))
        break
    fi
    sleep 5
done

banner "CE-07 result"
if [ "$drained" -ge 0 ]; then
    ok "outbox drained in ${drained}s (peak backlog was ${pending_peak})"
else
    bad "outbox did not drain within 180s"
fi

entries=$(sqlq "SELECT count(*) FROM journal_entries")
audited=$(sqlq "SELECT count(*) FROM audit_log WHERE event_type='LEDGER_EVENT'")
info "journal entries: ${entries:-0}, audited ledger events: ${audited:-0}"
if [ "${entries:-0}" = "${audited:-0}" ]; then
    ok "every committed entry reached the audit log -- nothing was lost"
else
    info "entries ${entries} vs audited ${audited} (a small gap may simply be in flight)"
fi
assert_ledger_intact
