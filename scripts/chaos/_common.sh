#!/usr/bin/env bash
# Shared helpers for the chaos experiments.
#
# Every experiment follows the same shape: state a hypothesis, record the
# baseline, inject a fault, observe, and evaluate ONE stated pass criterion.
# Running a fault and eyeballing a dashboard is not an experiment -- without a
# criterion fixed in advance, any outcome can be rationalised after the fact.

set -uo pipefail

COMPOSE="docker compose -f infra/docker-compose.yml -f infra/docker-compose.observability.yml --env-file .env"
PROM="${PROM:-http://localhost:9090}"
GRAFANA="${GRAFANA:-http://localhost:3000}"
GRAFANA_AUTH="${GRAFANA_AUTH:-admin:admin_local_dev_only}"
PG="docker exec tip-postgres psql -U ${POSTGRES_USER:-tip} -d ${POSTGRES_DB:-tip} -tAc"

banner() { printf '\n\033[1;36m=== %s ===\033[0m\n' "$1"; }
info()   { printf '  \033[36m[INFO]\033[0m %s\n' "$1"; }
ok()     { printf '  \033[32m[PASS]\033[0m %s\n' "$1"; }
bad()    { printf '  \033[31m[FAIL]\033[0m %s\n' "$1"; }

# Query Prometheus for a single instantaneous value.
promq() {
    curl -sf --get "${PROM}/api/v1/query" --data-urlencode "query=$1" 2>/dev/null \
        | grep -oP '"value":\[[^,]+,"\K[^"]+' | head -1
}

sqlq() { $PG "$1" 2>/dev/null | tr -d '[:space:]'; }

# Mark the timeline so a lag spike can be read against the fault that caused it
# rather than guessed at. This is what makes the recovery panel evidence.
annotate() {
    curl -sf -u "${GRAFANA_AUTH}" -X POST "${GRAFANA}/api/annotations" \
        -H "Content-Type: application/json" \
        -d "{\"text\":\"$1\",\"tags\":[\"chaos\",\"$2\"]}" >/dev/null 2>&1 \
        && info "annotated: $1" || info "annotation skipped (Grafana unreachable)"
}

# Wait until consumer lag returns to at most $1, or $2 seconds elapse.
# Echoes the seconds taken, or -1 on timeout.
wait_for_lag_drain() {
    local threshold="${1:-10}" timeout="${2:-300}" start elapsed lag
    start=$(date +%s)
    while true; do
        lag=$(promq 'sum(kafka_consumergroup_lag)')
        lag=${lag%%.*}; lag=${lag:-0}
        elapsed=$(( $(date +%s) - start ))
        if [ "$lag" -le "$threshold" ]; then echo "$elapsed"; return 0; fi
        if [ "$elapsed" -ge "$timeout" ]; then echo "-1"; return 1; fi
        sleep 5
    done
}

require_stack() {
    if ! docker ps --format '{{.Names}}' | grep -q tip-kafka; then
        bad "stack is not running. Start it first:"
        echo "     docker compose -f infra/docker-compose.yml -f infra/docker-compose.observability.yml --env-file .env up -d"
        exit 1
    fi
}

# Structural integrity, checked after every experiment. No fault may leave the
# ledger inconsistent -- that is the invariant the whole system exists to hold.
assert_ledger_intact() {
    local unbalanced entries lines
    unbalanced=$(sqlq "SELECT count(*) FROM (SELECT entry_id FROM journal_lines GROUP BY entry_id HAVING SUM(amount_minor) FILTER (WHERE direction='DEBIT') <> SUM(amount_minor) FILTER (WHERE direction='CREDIT')) q")
    entries=$(sqlq "SELECT count(*) FROM journal_entries")
    lines=$(sqlq "SELECT count(*) FROM journal_lines")

    if [ "${unbalanced:-1}" = "0" ]; then
        ok "ledger integrity intact (${entries} entries, ${lines} lines, 0 unbalanced)"
        return 0
    fi
    bad "ledger integrity VIOLATED: ${unbalanced} unbalanced entries"
    return 1
}
