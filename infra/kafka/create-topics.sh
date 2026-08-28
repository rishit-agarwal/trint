#!/usr/bin/env bash
# ============================================================================
# Create every topic declared in topics.yaml, then set the Schema Registry
# compatibility mode. Runs once, as a one-shot container, and must exit 0
# before any service starts.
#
# Idempotent: --if-not-exists means a re-run is a no-op, so `docker compose up`
# on an existing volume does not fail.
#
# Note this script is intentionally dependency-free -- it parses topics.yaml with
# awk rather than pulling a YAML library into the Kafka image. The file's shape
# is fixed and simple; adding a Python layer to a one-shot init container would
# cost more than it saves.
# ============================================================================
set -euo pipefail

BOOTSTRAP="${KAFKA_BOOTSTRAP_SERVERS:-kafka:9092}"
SCHEMA_REGISTRY="${SCHEMA_REGISTRY_URL:-http://schema-registry:8081}"
TOPICS_FILE="${TOPICS_FILE:-/config/topics.yaml}"
COMPATIBILITY="${SCHEMA_COMPATIBILITY:-BACKWARD}"

echo "==> Waiting for broker at ${BOOTSTRAP}"
until kafka-broker-api-versions --bootstrap-server "${BOOTSTRAP}" >/dev/null 2>&1; do
    echo "    broker not ready, retrying in 3s..."
    sleep 3
done
echo "    broker is up"

# --- Parse topics.yaml -------------------------------------------------------
# Emits one "name<TAB>partitions<TAB>rf<TAB>k=v,k=v" line per topic.
parse_topics() {
    awk '
        /^[[:space:]]*-[[:space:]]*name:/ {
            if (name != "") print name "\t" parts "\t" rf "\t" cfg
            name = $NF; parts = 1; rf = 1; cfg = ""; in_config = 0; next
        }
        /^[[:space:]]*partitions:/          { parts = $NF; next }
        /^[[:space:]]*replication_factor:/  { rf = $NF; next }
        /^[[:space:]]*config:/              { in_config = 1; next }
        /^[[:space:]]*comment:/             { in_config = 0; next }
        in_config && /^[[:space:]]+[a-z.]+:/ {
            key = $1; sub(/:$/, "", key)
            val = $2
            if (val != "" && val !~ /^#/) cfg = (cfg == "" ? "" : cfg ",") key "=" val
        }
        END { if (name != "") print name "\t" parts "\t" rf "\t" cfg }
    ' "${TOPICS_FILE}"
}

echo "==> Creating topics from ${TOPICS_FILE}"
while IFS=$'\t' read -r name partitions rf config; do
    [ -z "${name}" ] && continue

    config_args=""
    if [ -n "${config}" ]; then
        IFS=',' read -ra pairs <<< "${config}"
        for pair in "${pairs[@]}"; do
            config_args="${config_args} --config ${pair}"
        done
    fi

    echo "    ${name}  partitions=${partitions} rf=${rf}"
    # shellcheck disable=SC2086
    kafka-topics --bootstrap-server "${BOOTSTRAP}" \
        --create --if-not-exists \
        --topic "${name}" \
        --partitions "${partitions}" \
        --replication-factor "${rf}" \
        ${config_args}
done < <(parse_topics)

echo "==> Topics now present:"
kafka-topics --bootstrap-server "${BOOTSTRAP}" --list | sed 's/^/    /'

# --- Schema Registry compatibility ------------------------------------------
# BACKWARD: a new schema can read data written by the previous one. That is the
# right default when consumers are upgraded before producers, and it is what
# makes "add a field with a default" safe and "remove a required field" a
# registry-level rejection rather than a runtime deserialisation failure.
echo "==> Waiting for Schema Registry at ${SCHEMA_REGISTRY}"
until curl -sf "${SCHEMA_REGISTRY}/subjects" >/dev/null 2>&1; do
    echo "    registry not ready, retrying in 3s..."
    sleep 3
done

echo "==> Setting global compatibility to ${COMPATIBILITY}"
curl -sf -X PUT "${SCHEMA_REGISTRY}/config" \
    -H "Content-Type: application/vnd.schemaregistry.v1+json" \
    -d "{\"compatibility\": \"${COMPATIBILITY}\"}" | sed 's/^/    /'
echo

echo "==> kafka-init complete"
