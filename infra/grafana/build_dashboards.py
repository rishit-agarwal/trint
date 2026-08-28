"""Generate the four Grafana dashboards as JSON.

Written as a generator rather than four hand-maintained JSON files. Grafana
dashboard JSON is verbose and repetitive -- a panel is ~40 lines of boilerplate
around one PromQL expression -- and hand-edited copies drift: someone fixes a
unit or a threshold on one panel and not its three siblings.

The rule the PRD sets, and this file follows: **every panel must answer a
question someone would actually ask during an incident.** Panels that exist
because a metric happened to be available are noise, and noise on a dashboard is
worse than a missing panel because it costs attention during the exact minutes
attention is scarcest.

    python infra/grafana/build_dashboards.py
"""

from __future__ import annotations

import json
import pathlib

OUT_DIR = pathlib.Path(__file__).parent / "provisioning" / "dashboards"

DS = {"type": "prometheus", "uid": "${DS_PROMETHEUS}"}


def target(expr: str, legend: str = "", instant: bool = False) -> dict:
    return {
        "datasource": DS,
        "expr": expr,
        "legendFormat": legend,
        "refId": chr(65 + target.counter % 26),
        "instant": instant,
        "range": not instant,
    }


target.counter = 0


def _next_ref() -> str:
    target.counter += 1
    return chr(64 + target.counter % 26)


def stat(title: str, expr: str, unit: str = "short", decimals: int = 2,
         thresholds: list | None = None, description: str = "",
         grid: dict | None = None) -> dict:
    return {
        "type": "stat",
        "title": title,
        "description": description,
        "datasource": DS,
        "gridPos": grid or {"h": 4, "w": 6, "x": 0, "y": 0},
        "fieldConfig": {
            "defaults": {
                "unit": unit,
                "decimals": decimals,
                "color": {"mode": "thresholds"},
                "thresholds": {
                    "mode": "absolute",
                    "steps": thresholds or [{"color": "green", "value": None}],
                },
            },
            "overrides": [],
        },
        "options": {
            "reduceOptions": {"calcs": ["lastNonNull"], "fields": "", "values": False},
            "textMode": "auto",
            "colorMode": "value",
            "graphMode": "area",
        },
        "targets": [{"datasource": DS, "expr": expr, "refId": "A"}],
    }


def timeseries(title: str, targets: list[tuple[str, str]], unit: str = "short",
               description: str = "", grid: dict | None = None,
               stacked: bool = False, decimals: int | None = None) -> dict:
    return {
        "type": "timeseries",
        "title": title,
        "description": description,
        "datasource": DS,
        "gridPos": grid or {"h": 8, "w": 12, "x": 0, "y": 0},
        "fieldConfig": {
            "defaults": {
                "unit": unit,
                "decimals": decimals,
                "custom": {
                    "drawStyle": "line",
                    "lineWidth": 2,
                    "fillOpacity": 20 if stacked else 8,
                    "showPoints": "never",
                    "stacking": {"mode": "normal" if stacked else "none"},
                },
            },
            "overrides": [],
        },
        "options": {
            "legend": {"displayMode": "table", "placement": "bottom",
                       "calcs": ["last", "max"]},
            "tooltip": {"mode": "multi", "sort": "desc"},
        },
        "targets": [
            {"datasource": DS, "expr": expr, "legendFormat": legend, "refId": chr(65 + i)}
            for i, (expr, legend) in enumerate(targets)
        ],
    }


def heatmap(title: str, expr: str, description: str = "",
            grid: dict | None = None, unit: str = "s") -> dict:
    return {
        "type": "heatmap",
        "title": title,
        "description": description,
        "datasource": DS,
        "gridPos": grid or {"h": 8, "w": 12, "x": 0, "y": 0},
        "options": {
            "calculate": False,
            "cellGap": 1,
            "color": {"mode": "scheme", "scheme": "Turbo", "steps": 64},
            "yAxis": {"unit": unit},
        },
        "targets": [{"datasource": DS, "expr": expr, "format": "heatmap",
                     "legendFormat": "{{le}}", "refId": "A"}],
    }


def table(title: str, expr: str, description: str = "", grid: dict | None = None) -> dict:
    return {
        "type": "table",
        "title": title,
        "description": description,
        "datasource": DS,
        "gridPos": grid or {"h": 8, "w": 12, "x": 0, "y": 0},
        "options": {"showHeader": True},
        "targets": [{"datasource": DS, "expr": expr, "format": "table",
                     "instant": True, "refId": "A"}],
    }


def piechart(title: str, expr: str, description: str = "", grid: dict | None = None) -> dict:
    return {
        "type": "piechart",
        "title": title,
        "description": description,
        "datasource": DS,
        "gridPos": grid or {"h": 8, "w": 8, "x": 0, "y": 0},
        "options": {
            "legend": {"displayMode": "table", "placement": "right",
                       "values": ["value", "percent"]},
            "reduceOptions": {"calcs": ["lastNonNull"], "values": False},
        },
        "targets": [{"datasource": DS, "expr": expr,
                     "legendFormat": "{{decision}}", "refId": "A"}],
    }


def text(title: str, content: str, grid: dict | None = None) -> dict:
    return {
        "type": "text",
        "title": title,
        "gridPos": grid or {"h": 6, "w": 12, "x": 0, "y": 0},
        "options": {"mode": "markdown", "content": content},
    }


def row(title: str, y: int) -> dict:
    return {
        "type": "row",
        "title": title,
        "gridPos": {"h": 1, "w": 24, "x": 0, "y": y},
        "collapsed": False,
        "panels": [],
    }


def dashboard(uid: str, title: str, description: str, panels: list[dict],
              refresh: str = "10s") -> dict:
    return {
        "uid": uid,
        "title": title,
        "description": description,
        "tags": ["nostro"],
        "timezone": "browser",
        "editable": True,
        "schemaVersion": 39,
        "version": 1,
        "refresh": refresh,
        "time": {"from": "now-30m", "to": "now"},
        "templating": {
            "list": [
                {
                    "name": "DS_PROMETHEUS",
                    "type": "datasource",
                    "query": "prometheus",
                    "current": {"text": "Prometheus", "value": "Prometheus"},
                    "hide": 0,
                }
            ]
        },
        # Chaos experiments annotate the timeline, so a lag spike can be read
        # against the injection that caused it rather than guessed at.
        "annotations": {
            "list": [
                {
                    "builtIn": 1,
                    "datasource": {"type": "grafana", "uid": "-- Grafana --"},
                    "enable": True,
                    "hide": True,
                    "iconColor": "rgba(0, 211, 255, 1)",
                    "name": "Annotations & Alerts",
                    "type": "dashboard",
                },
                {
                    "datasource": {"type": "grafana", "uid": "-- Grafana --"},
                    "enable": True,
                    "iconColor": "red",
                    "name": "Chaos experiments",
                    "target": {"limit": 100, "matchAny": False,
                               "tags": ["chaos"], "type": "tags"},
                },
            ]
        },
        "panels": panels,
    }


# ---------------------------------------------------------------- dashboard 1

def pipeline_health() -> dict:
    panels = [
        row("Overview", 0),
        stat("Throughput", "tip:throughput_msgs_per_sec", "reqps", 1,
             description="Transactions entering the pipeline.",
             grid={"h": 4, "w": 6, "x": 0, "y": 1}),
        stat("Pipeline completion ratio",
             "tip:pipeline_completion_ratio", "percentunit", 4,
             thresholds=[{"color": "red", "value": None},
                         {"color": "orange", "value": 0.99},
                         {"color": "green", "value": 0.999}],
             description=(
                 "Committed / produced. **The single number that says whether "
                 "anything is falling on the floor.** At steady state this sits "
                 "at 1.0; below it, something is lagging or lost and the other "
                 "panels say which."),
             grid={"h": 4, "w": 6, "x": 6, "y": 1}),
        stat("End-to-end p99", "tip:e2e_latency_p99", "s", 3,
             thresholds=[{"color": "green", "value": None},
                         {"color": "orange", "value": 0.5},
                         {"color": "red", "value": 1.0}],
             description="Publish to ledger commit.",
             grid={"h": 4, "w": 6, "x": 12, "y": 1}),
        stat("Consumer lag", "tip:consumer_lag_total", "short", 0,
             thresholds=[{"color": "green", "value": None},
                         {"color": "orange", "value": 1000},
                         {"color": "red", "value": 10000}],
             description="Total across all groups. Growing lag means the system "
                         "is no longer draining as fast as it fills.",
             grid={"h": 4, "w": 6, "x": 18, "y": 1}),

        row("Rate", 5),
        timeseries(
            "Produced vs scored vs committed",
            [("tip:throughput_msgs_per_sec", "produced"),
             ("tip:scored_per_sec", "scored"),
             ("tip:committed_per_sec", "committed")],
            unit="reqps",
            description=(
                "Three lines on one axis, deliberately. **Divergence between "
                "them is the fastest visual signal that a stage is falling "
                "behind** -- and which stage it is."),
            grid={"h": 8, "w": 24, "x": 0, "y": 6}),

        row("Errors", 14),
        timeseries(
            "The five error rates",
            [("tip:deserialization_error_rate", "deserialization"),
             ("tip:retry_rate", "retry"),
             ("tip:dlq_rate", "DLQ"),
             ("tip:degraded_scoring_rate", "degraded scoring"),
             ("tip:outbox_relay_failure_rate", "outbox relay")],
            unit="percentunit", stacked=True,
            description=(
                "'Error rate' is ambiguous, so all five are defined explicitly "
                "and graphed together. Healthy is zero everywhere except DLQ "
                "during CE-05 and degraded scoring during CE-06."),
            grid={"h": 8, "w": 24, "x": 0, "y": 15}),

        row("Duration", 23),
        timeseries(
            "End-to-end latency percentiles",
            [("tip:e2e_latency_p50", "p50"),
             ("tip:e2e_latency_p95", "p95"),
             ("tip:e2e_latency_p99", "p99")],
            unit="s",
            grid={"h": 8, "w": 12, "x": 0, "y": 24}),
        heatmap(
            "End-to-end latency distribution",
            "sum(rate(tip_e2e_latency_seconds_bucket[1m])) by (le)",
            description="Buckets are set explicitly (10ms..10s); Micrometer's "
                        "defaults do not resolve a p99 in this range.",
            grid={"h": 8, "w": 12, "x": 12, "y": 24}),

        row("Per stage", 32),
        timeseries(
            "Which stage owns the latency",
            [("histogram_quantile(0.99, sum(rate(tip_produce_duration_seconds_bucket[5m])) by (le))",
              "produce p99"),
             ('histogram_quantile(0.99, sum(rate(tip_scoring_duration_seconds_bucket{stage="feature_assembly"}[5m])) by (le))',
              "feature assembly p99"),
             ("tip:inference_latency_p99", "inference p99"),
             ("histogram_quantile(0.99, sum(rate(tip_ledger_commit_duration_seconds_bucket[5m])) by (le))",
              "ledger commit p99")],
            unit="s",
            description="Four series, so a latency regression can be attributed "
                        "to a stage instead of investigated from scratch.",
            grid={"h": 8, "w": 24, "x": 0, "y": 33}),
    ]
    return dashboard(
        "tip-pipeline-health", "1 · Pipeline Health (RED)",
        "Rate, errors, duration for the whole pipeline. Start here.", panels)


# ---------------------------------------------------------------- dashboard 2

def kafka_lag() -> dict:
    panels = [
        row("Lag", 0),
        timeseries(
            "Consumer lag by group and topic",
            [("sum(kafka_consumergroup_lag) by (consumergroup, topic)",
              "{{consumergroup}} / {{topic}}")],
            grid={"h": 8, "w": 12, "x": 0, "y": 1}),
        timeseries(
            "Lag by partition",
            [("sum(kafka_consumergroup_lag) by (topic, partition)",
              "{{topic}} p{{partition}}")],
            description=(
                "Reveals skew. Messages are keyed by accountRef, so one very "
                "active account concentrates on one partition -- visible here as "
                "a single line climbing while the others stay flat."),
            grid={"h": 8, "w": 12, "x": 12, "y": 1}),

        row("Recovery", 9),
        timeseries(
            "Lag with chaos annotations",
            [("sum(kafka_consumergroup_lag)", "total lag")],
            description=(
                "**This panel is the consumer-lag-recovery evidence.** Chaos "
                "scripts write a Grafana annotation at injection, so the spike "
                "and its cause line up on one timeline and the recovery time can "
                "be read off directly."),
            grid={"h": 9, "w": 24, "x": 0, "y": 10}),

        row("Throughput", 19),
        timeseries(
            "Broker throughput",
            [("sum(rate(kafka_topic_partition_current_offset[1m])) by (topic)",
              "{{topic}} msgs/s")],
            unit="reqps",
            grid={"h": 8, "w": 12, "x": 0, "y": 20}),
        timeseries(
            "Records consumed per second",
            [('sum(rate(kafka_consumer_fetch_manager_records_consumed_total[1m])) by (client_id)',
              "{{client_id}}")],
            unit="reqps",
            grid={"h": 8, "w": 12, "x": 12, "y": 20}),

        row("Topics", 28),
        table(
            "Topic high-water marks",
            "sum(kafka_topic_partition_current_offset) by (topic)",
            description="Offsets per topic, for reconciling produced counts "
                        "against committed counts by hand when needed.",
            grid={"h": 8, "w": 24, "x": 0, "y": 29}),
    ]
    return dashboard(
        "tip-kafka-lag", "2 · Kafka & Consumer Lag",
        "Lag, skew, and recovery after induced failure.", panels)


# ---------------------------------------------------------------- dashboard 3

def fraud_model() -> dict:
    panels = [
        row("Decisions", 0),
        piechart("Decision mix", "sum(tip_decisions_total) by (decision)",
                 description="APPROVE / REVIEW / DECLINE / DEGRADED.",
                 grid={"h": 8, "w": 8, "x": 0, "y": 1}),
        timeseries(
            "Decision rate by type",
            [("sum(rate(tip_decisions_total[1m])) by (decision)", "{{decision}}")],
            unit="reqps", stacked=True,
            grid={"h": 8, "w": 10, "x": 8, "y": 1}),
        stat("DECLINE rate vs 3.5% base rate",
             'sum(rate(tip_decisions_total{decision="DECLINE"}[5m])) '
             '/ clamp_min(sum(rate(tip_decisions_total[5m])), 0.001)',
             "percentunit", 4,
             description=(
                 "The dataset's fraud base rate is ~3.5%. A DECLINE rate far "
                 "above that means the threshold is too aggressive; far below "
                 "means DECLINE is effectively disabled."),
             grid={"h": 8, "w": 6, "x": 18, "y": 1}),

        row("Score distribution", 9),
        heatmap(
            "Risk score distribution over time",
            "sum(rate(tip_risk_score_bucket[1m])) by (le)",
            description=(
                "**A drifting histogram is visible here before any metric "
                "moves.** If the score distribution shifts while PR-AUC is still "
                "unmeasured in production, this is the earliest warning "
                "available."),
            unit="none",
            grid={"h": 9, "w": 24, "x": 0, "y": 10}),

        row("Latency", 19),
        timeseries(
            "Inference latency",
            [('histogram_quantile(0.50, sum(rate(tip_scoring_duration_seconds_bucket{stage="inference"}[5m])) by (le))', "p50"),
             ('histogram_quantile(0.95, sum(rate(tip_scoring_duration_seconds_bucket{stage="inference"}[5m])) by (le))', "p95"),
             ("tip:inference_latency_p99", "p99")],
            unit="s",
            description="PRD budget: p50 < 2ms, p99 < 10ms.",
            grid={"h": 8, "w": 8, "x": 0, "y": 20}),
        timeseries(
            "Feature assembly p99",
            [('histogram_quantile(0.99, sum(rate(tip_scoring_duration_seconds_bucket{stage="feature_assembly"}[5m])) by (le))', "p99")],
            unit="s",
            description="PRD budget: p99 < 3ms.",
            grid={"h": 8, "w": 8, "x": 8, "y": 20}),
        timeseries(
            "Inference batch size",
            [("histogram_quantile(0.50, sum(rate(tip_scoring_batch_size_bucket[5m])) by (le))", "p50"),
             ("histogram_quantile(0.95, sum(rate(tip_scoring_batch_size_bucket[5m])) by (le))", "p95")],
            description="One tensor per poll. Larger batches amortise per-call "
                        "overhead; the difference is the answer to 'how would "
                        "you optimise inference throughput'.",
            grid={"h": 8, "w": 8, "x": 16, "y": 20}),

        row("Health", 28),
        timeseries(
            "Circuit breaker state",
            [('resilience4j_circuitbreaker_state{name="onnxScoring"}', "{{state}}")],
            description="Open means the model is failing or slow. Transactions "
                        "still settle -- as DEGRADED, to SUSPENSE -- they are "
                        "never dropped.",
            grid={"h": 8, "w": 8, "x": 0, "y": 29}),
        timeseries(
            "Degraded scoring rate",
            [("tip:degraded_scoring_rate", "degraded")],
            unit="percentunit",
            grid={"h": 8, "w": 8, "x": 8, "y": 29}),
        stat("Model load time", "tip_model_load_seconds", "s", 3,
             thresholds=[{"color": "green", "value": None},
                         {"color": "red", "value": 3}],
             description="PRD budget: < 3s, readiness stays false until loaded.",
             grid={"h": 8, "w": 8, "x": 16, "y": 29}),
    ]
    return dashboard(
        "tip-fraud-model", "3 · Fraud Model",
        "Decisions, score drift, serving latency, and model health.", panels)


# ---------------------------------------------------------------- dashboard 4

def ledger_correctness() -> dict:
    panels = [
        row("Outbox", 0),
        timeseries(
            "Unpublished outbox rows",
            [("tip_outbox_pending_rows", "pending")],
            description=(
                "**Pending rows climbing while commits continue means the relay "
                "is down. This is the dual-write failure made visible.** Nothing "
                "is lost -- the rows are durable -- but downstream is blind until "
                "the relay drains."),
            grid={"h": 8, "w": 8, "x": 0, "y": 1}),
        timeseries(
            "Outbox relay lag",
            [("tip_outbox_relay_lag_seconds", "oldest unpublished row age")],
            unit="s",
            grid={"h": 8, "w": 8, "x": 8, "y": 1}),
        stat("Relay throughput", "sum(rate(tip_outbox_published_total[1m]))",
             "reqps", 1,
             grid={"h": 8, "w": 8, "x": 16, "y": 1}),

        row("Integrity", 9),
        stat("Reconciliation mismatches", "tip_reconciliation_mismatches", "short", 0,
             thresholds=[{"color": "green", "value": None},
                         {"color": "red", "value": 1}],
             description=(
                 "Green at zero, red otherwise. Any non-zero value is a genuine "
                 "defect: the double-entry trigger and the unique constraint make "
                 "an inconsistent ledger impossible, so this cannot be a tuning "
                 "problem."),
             grid={"h": 6, "w": 8, "x": 0, "y": 10}),
        stat("Duplicates suppressed", "sum(tip_ledger_duplicates_suppressed_total)",
             "short", 0,
             description=(
                 "Redelivered transactions caught by the idempotency constraint. "
                 "**A healthy non-zero number** -- it means at-least-once delivery "
                 "is happening and being handled correctly."),
             grid={"h": 6, "w": 8, "x": 8, "y": 10}),
        stat("Unbalanced rejections", "sum(tip_ledger_unbalanced_rejections_total)",
             "short", 0,
             thresholds=[{"color": "green", "value": None},
                         {"color": "red", "value": 1}],
             grid={"h": 6, "w": 8, "x": 16, "y": 10}),

        row("Dead letters", 16),
        timeseries(
            "DLT messages by reason",
            [("sum(rate(tip_dlt_messages_total[1m])) by (reason)", "{{reason}}")],
            unit="reqps",
            description="Expected only during CE-05.",
            grid={"h": 8, "w": 12, "x": 0, "y": 17}),
        timeseries(
            "Retry attempts",
            [("sum(rate(tip_retry_attempts_total[1m]))", "retries/s")],
            unit="reqps",
            grid={"h": 8, "w": 12, "x": 12, "y": 17}),

        row("Database", 25),
        timeseries(
            "Postgres connections",
            [("sum(pg_stat_activity_count) by (state)", "{{state}}")],
            grid={"h": 8, "w": 8, "x": 0, "y": 26}),
        timeseries(
            "Transactions per second",
            [("sum(rate(pg_stat_database_xact_commit[1m]))", "commits"),
             ("sum(rate(pg_stat_database_xact_rollback[1m]))", "rollbacks")],
            unit="reqps",
            grid={"h": 8, "w": 8, "x": 8, "y": 26}),
        timeseries(
            "Ledger commit latency p99",
            [("histogram_quantile(0.99, sum(rate(tip_ledger_commit_duration_seconds_bucket[5m])) by (le))",
              "p99")],
            unit="s",
            grid={"h": 8, "w": 8, "x": 16, "y": 26}),

        row("Audit", 34),
        timeseries(
            "Audit append rate vs duplicates dropped",
            [("sum(rate(tip_audit_records_total[1m]))", "recorded"),
             ("sum(rate(tip_audit_duplicates_dropped_total[1m]))", "duplicates dropped")],
            unit="reqps",
            description="Duplicates dropped is expected to be non-zero: outbox "
                        "delivery is at-least-once by construction.",
            grid={"h": 8, "w": 24, "x": 0, "y": 35}),
    ]
    return dashboard(
        "tip-ledger-correctness", "4 · Ledger & Correctness",
        "Outbox health, ledger integrity, dead letters, and the audit trail.",
        panels)


def main() -> None:
    OUT_DIR.mkdir(parents=True, exist_ok=True)
    boards = {
        "01-pipeline-health.json": pipeline_health(),
        "02-kafka-lag.json": kafka_lag(),
        "03-fraud-model.json": fraud_model(),
        "04-ledger-correctness.json": ledger_correctness(),
    }
    for name, board in boards.items():
        path = OUT_DIR / name
        path.write_text(json.dumps(board, indent=2), encoding="utf-8", newline="\n")
        panel_count = sum(1 for p in board["panels"] if p["type"] != "row")
        print(f"{name}: {panel_count} panels")


if __name__ == "__main__":
    main()
