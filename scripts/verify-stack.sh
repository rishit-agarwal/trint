#!/usr/bin/env bash
# ============================================================================
# Assert that the running stack matches what infra/ declares.
#
# The unit tests verify code and schema. This verifies the DEPLOYED topology:
# containers healthy, topics present with the declared partition counts and
# retention, Schema Registry on the right compatibility mode.
#
# Those are exactly the things that drift silently. A topic auto-created with one
# partition still works -- it just quietly caps consumer parallelism at one, and
# nothing fails until you try to scale.
#
#   ./scripts/verify-stack.sh
#
# Exits non-zero on the first failure, so it is usable as a CI gate.
# ============================================================================
set -uo pipefail

COMPOSE_FILE="${COMPOSE_FILE:-infra/docker-compose.yml}"
ENV_FILE="${ENV_FILE:-.env}"
BOOTSTRAP="${BOOTSTRAP:-localhost:9093}"
KAFKA_CONTAINER="${KAFKA_CONTAINER:-tip-kafka}"
PG_CONTAINER="${PG_CONTAINER:-tip-postgres}"
REGISTRY_CONTAINER="${REGISTRY_CONTAINER:-tip-schema-registry}"

PASS=0
FAIL=0

ok()   { printf '  \033[32m[PASS]\033[0m %s\n' "$1"; PASS=$((PASS + 1)); }
bad()  { printf '  \033[31m[FAIL]\033[0m %s\n' "$1"; printf '         %s\n' "${2:-}"; FAIL=$((FAIL + 1)); }
head_() { printf '\n\033[1m%s\033[0m\n' "$1"; }

expect_eq() {  # description, expected, actual
    if [ "$2" = "$3" ]; then ok "$1"; else bad "$1" "expected '$2', got '$3'"; fi
}

# ---------------------------------------------------------------- containers
head_ "Containers"

for c in "$KAFKA_CONTAINER" "$PG_CONTAINER" "$REGISTRY_CONTAINER"; do
    state=$(docker inspect --format '{{.State.Status}}' "$c" 2>/dev/null || echo "missing")
    health=$(docker inspect --format '{{if .State.Health}}{{.State.Health.Status}}{{else}}none{{end}}' "$c" 2>/dev/null || echo "none")
    if [ "$state" = "running" ] && { [ "$health" = "healthy" ] || [ "$health" = "none" ]; }; then
        ok "$c is running and healthy"
    else
        bad "$c" "state=$state health=$health"
    fi
done

init_exit=$(docker inspect --format '{{.State.ExitCode}}' tip-kafka-init 2>/dev/null || echo "missing")
expect_eq "kafka-init completed successfully" "0" "$init_exit"

# -------------------------------------------------------------------- topics
head_ "Topics"

kt() { docker exec "$KAFKA_CONTAINER" kafka-topics --bootstrap-server "$BOOTSTRAP" "$@" 2>/dev/null; }
kc() { docker exec "$KAFKA_CONTAINER" kafka-configs --bootstrap-server "$BOOTSTRAP" "$@" 2>/dev/null; }

# name:partitions:retention_ms -- must match infra/kafka/topics.yaml
EXPECTED="transactions.raw:6:604800000
transactions.scored:6:604800000
transactions.scored.retry:6:604800000
transactions.scored.DLT:3:2592000000
ledger.events:6:2592000000"

existing=$(kt --list)

while IFS=: read -r name want_parts want_retention; do
    [ -z "$name" ] && continue

    if ! grep -qx "$name" <<< "$existing"; then
        bad "$name exists" "not found on the broker"
        continue
    fi

    got_parts=$(kt --describe --topic "$name" | head -1 | grep -oP 'PartitionCount:\s*\K\d+')
    expect_eq "$name partitions" "$want_parts" "${got_parts:-none}"

    got_retention=$(kc --entity-type topics --entity-name "$name" --describe \
        | grep -oP 'retention\.ms=\K\d+' | head -1)
    expect_eq "$name retention.ms" "$want_retention" "${got_retention:-unset}"
done <<< "$EXPECTED"

# Nothing should have been auto-created behind our backs. Internal topics
# (leading underscore) are Kafka's and Schema Registry's own business.
unexpected=$(grep -v '^_' <<< "$existing" | while read -r t; do
    grep -q "^${t}:" <<< "$EXPECTED" || echo "$t"
done)
if [ -z "$unexpected" ]; then
    ok "no unexpected topics (auto-create is off)"
else
    bad "unexpected topics present" "$(tr '\n' ' ' <<< "$unexpected")"
fi

# ----------------------------------------------------------- schema registry
head_ "Schema Registry"

compat=$(docker exec "$REGISTRY_CONTAINER" curl -sf http://localhost:8081/config 2>/dev/null \
    | grep -oP '"compatibilityLevel"\s*:\s*"\K[A-Z_]+')
expect_eq "global compatibility mode" "BACKWARD" "${compat:-unreachable}"

# -------------------------------------------------------------------- kafka
head_ "Broker configuration"

autocreate=$(docker exec "$KAFKA_CONTAINER" \
    kafka-configs --bootstrap-server "$BOOTSTRAP" --entity-type brokers --entity-default --describe 2>/dev/null \
    | grep -oP 'auto\.create\.topics\.enable=\K\S+' | head -1)
# Falls back to the env var when not overridden dynamically, which is our case.
if [ -z "$autocreate" ]; then
    autocreate=$(docker inspect --format '{{range .Config.Env}}{{println .}}{{end}}' "$KAFKA_CONTAINER" \
        | grep -oP '^KAFKA_AUTO_CREATE_TOPICS_ENABLE=\K.*')
fi
expect_eq "auto.create.topics.enable is off" "false" "${autocreate:-unknown}"

# ------------------------------------------------------------------ postgres
head_ "Postgres"

pg() { docker exec "$PG_CONTAINER" psql -U "${POSTGRES_USER:-tip}" -d "${POSTGRES_DB:-tip}" -tAc "$1" 2>/dev/null | tr -d '[:space:]'; }

if [ "$(pg 'SELECT 1')" = "1" ]; then
    ok "accepting connections"
else
    bad "accepting connections" "psql query failed"
fi

# The schema is applied by ledger-service at boot. Report rather than fail when
# it has not run yet -- this script is about the topology, not the migration.
tables=$(pg "SELECT count(*) FROM pg_tables WHERE schemaname='public'")
if [ "${tables:-0}" -ge 6 ]; then
    ok "schema present ($tables tables)"
    unbalanced=$(pg "SELECT count(*) FROM (SELECT entry_id FROM journal_lines GROUP BY entry_id HAVING SUM(amount_minor) FILTER (WHERE direction='DEBIT') <> SUM(amount_minor) FILTER (WHERE direction='CREDIT')) q")
    expect_eq "no unbalanced journal entries (AC-05)" "0" "${unbalanced:-?}"
    orphan=$(pg "SELECT count(*) FROM outbox WHERE published_at IS NULL")
    printf '  \033[36m[INFO]\033[0m outbox pending rows: %s\n' "${orphan:-?}"
else
    printf '  \033[33m[SKIP]\033[0m schema not migrated yet (%s tables) -- ledger-service has not run\n' "${tables:-0}"
fi

# -------------------------------------------------------------------- result
head_ "Result"
printf '  %d passed, %d failed\n\n' "$PASS" "$FAIL"
[ "$FAIL" -eq 0 ] || exit 1
