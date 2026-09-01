#!/usr/bin/env bash
# Block until every service reports healthy, or time out.
#
# Used to measure cold-start-to-healthy (AC-01), so it reports the elapsed time
# rather than merely exiting zero:
#
#   time (make up && ./scripts/wait-healthy.sh)
#
# Readiness rather than liveness, deliberately. A JVM answers liveness within a
# second or two of starting; the scoring service is not actually ready until the
# ONNX model is loaded, and reporting the wrong one would understate cold start by
# exactly the interesting part.
set -uo pipefail

TIMEOUT="${TIMEOUT:-300}"
CONTAINERS="${CONTAINERS:-tip-kafka tip-schema-registry tip-postgres tip-replay-producer tip-fraud-scoring tip-ledger tip-audit}"

start=$(date +%s)
printf '\033[1mWaiting for services to become healthy (timeout %ss)\033[0m\n' "$TIMEOUT"

while true; do
    all_healthy=true
    line=""

    for c in $CONTAINERS; do
        if ! docker inspect "$c" >/dev/null 2>&1; then
            line="${line}  ${c}: absent\n"; all_healthy=false; continue
        fi

        state=$(docker inspect --format '{{.State.Status}}' "$c" 2>/dev/null)
        health=$(docker inspect --format '{{if .State.Health}}{{.State.Health.Status}}{{else}}none{{end}}' "$c" 2>/dev/null)

        if [ "$state" = "running" ] && { [ "$health" = "healthy" ] || [ "$health" = "none" ]; }; then
            line="${line}  \033[32m✓\033[0m ${c}\n"
        else
            line="${line}  \033[33m…\033[0m ${c} (${state}/${health})\n"
            all_healthy=false
        fi
    done

    elapsed=$(( $(date +%s) - start ))

    if [ "$all_healthy" = true ]; then
        printf "$line"
        printf '\n\033[32mAll healthy in %ss\033[0m\n' "$elapsed"
        printf 'Record this against AC-01 (budget: under 5 minutes).\n'
        exit 0
    fi

    if [ "$elapsed" -ge "$TIMEOUT" ]; then
        printf "$line"
        printf '\n\033[31mTimed out after %ss\033[0m\n' "$elapsed"
        printf 'Check logs:  docker compose -f infra/docker-compose.yml logs --tail=50\n'
        exit 1
    fi

    sleep 5
done
