#!/usr/bin/env bash
# Run every chaos experiment in sequence and emit the results table.
#
# Order matters. The destructive process kills come first, while the system is
# clean and their effects are unambiguous; the network partition comes last
# because netem rules occasionally outlive the container that set them and can
# contaminate a subsequent run.
#
# Each experiment expects steady load. In another terminal:
#   docker compose -f infra/docker-compose.yml -f infra/docker-compose.observability.yml \
#     -f infra/docker-compose.load.yml --env-file .env --profile load \
#     run --rm k6 run /scripts/lt-02-steady.js
source "$(dirname "$0")/_common.sh"
cd "$(dirname "$0")/../.." || exit 1

RESULTS="docs/chaos-results.md"
EXPERIMENTS=(
    ce-01-kill-scoring
    ce-02-kill-ledger
    ce-03-broker-restart
    ce-04-postgres-freeze
    ce-05-poison-message
    ce-06-slow-model
    ce-07-outbox-failure
    ce-08-network-partition
)

banner "Running ${#EXPERIMENTS[@]} chaos experiments"
info "results will be appended to ${RESULTS}"

for exp in "${EXPERIMENTS[@]}"; do
    banner "$exp"
    bash "scripts/chaos/${exp}.sh" 2>&1 | tee "/tmp/${exp}.log"
    info "cooling down 30s before the next experiment..."
    sleep 30
done

banner "All experiments complete"
info "Review /tmp/ce-*.log and record outcomes in ${RESULTS}"
