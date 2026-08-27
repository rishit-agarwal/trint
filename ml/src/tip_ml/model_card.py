"""Generate `model_card.md` from the measured metrics.

Generated rather than hand-written so the card can never drift from the run that
produced the model. Every number here comes out of `metrics.json`; nothing is
typed by hand, and there is no template slot that can be filled with an estimate.
"""

from __future__ import annotations

import json
import logging

from . import config

log = logging.getLogger(__name__)

SYNTHETIC_BANNER = """> [!WARNING]
> **This model was trained on SYNTHETIC data.** The metrics below describe a
> generated distribution, not the IEEE-CIS dataset. They exist to exercise the
> serving contract end to end and must never be quoted in the README, a CV, or
> anywhere else. Re-run the pipeline against the real dataset before reporting
> anything.
"""


def _fmt(x: float, places: int = 4) -> str:
    return f"{x:.{places}f}"


def render(metrics: dict) -> str:
    xgb = metrics["xgboost_test"]
    lr = metrics["baseline_lr_test"]
    th = metrics["thresholds"]
    splits = metrics["splits"]

    lines: list[str] = []
    if metrics.get("synthetic"):
        lines += [SYNTHETIC_BANNER, ""]

    lines += [
        "# Model Card - Fraud Scoring (thin baseline)",
        "",
        f"- **Model version:** `{metrics['modelVersion']}`",
        f"- **Dataset:** {metrics['dataset']}",
        f"- **Trained at:** {metrics['trainedAt']}",
        f"- **Git SHA:** `{metrics['gitSha']}`",
        f"- **Algorithm:** XGBoost (`hist`), {metrics['best_iteration']} boosting "
        f"rounds at best iteration, `scale_pos_weight`="
        f"{metrics['scale_pos_weight']:.2f}",
        "",
        "## Data and split",
        "",
        "Temporal split on `TransactionDT`, sorted ascending, cut 70 / 10 / 20. "
        "No shuffle and no k-fold on the time axis: a random split lets the model "
        "see transactions that occurred after those it is evaluated on, which "
        "inflates every metric.",
        "",
        "| Split | Rows | Purpose |",
        "|---|---|---|",
        f"| Train | {splits['train']:,} | Fit encoders and model |",
        f"| Validation | {splits['val']:,} | Early stopping, threshold selection |",
        f"| Test | {splits['test']:,} | Held out; streamed by the replay producer |",
        "",
        "## Metrics (held-out test split)",
        "",
        "| Metric | XGBoost | LR baseline |",
        "|---|---|---|",
        f"| **PR-AUC** (headline) | **{_fmt(xgb['pr_auc'])}** | {_fmt(lr['pr_auc'])} |",
        f"| Brier score | {_fmt(xgb['brier'], 5)} | {_fmt(lr['brier'], 5)} |",
        f"| ROC-AUC (demoted) | {_fmt(xgb['roc_auc_demoted'])} | "
        f"{_fmt(lr['roc_auc_demoted'])} |",
        "",
        f"XGBoost PR-AUC is {metrics['pr_auc_lift_over_baseline']:.2f}x the logistic-"
        "regression baseline.",
        "",
        "**Accuracy is deliberately not reported.** At this base rate "
        f"({100 * xgb['base_rate']:.2f}% positive) a model predicting \"never fraud\" "
        f"scores {100 * (1 - xgb['base_rate']):.1f}%, and including that number "
        "invites the reader to anchor on it. ROC-AUC is shown but demoted for a "
        "related reason: the false-positive-rate denominator is dominated by the "
        "negative class, so it stays flattering even for a poor review queue.",
        "",
        "### Recall at fixed precision",
        "",
        "| Precision floor | Recall | Threshold |",
        "|---|---|---|",
    ]
    for target, v in xgb["recall_at_precision"].items():
        lines.append(f"| {target} | {_fmt(v['recall'])} | {_fmt(v['threshold'])} |")

    lines += [
        "",
        "### Precision@k (review-queue framing)",
        "",
        "| k | Precision@k |",
        "|---|---|",
    ]
    for k, v in xgb["precision_at_k"].items():
        lines.append(f"| {k} | {_fmt(v)} |")

    at = xgb.get("at_threshold")
    if at:
        lines += [
            "",
            "### At the operating (review) threshold",
            "",
            f"- Threshold: `{_fmt(at['threshold'], 6)}`",
            f"- Precision {_fmt(at['precision'])}, recall {_fmt(at['recall'])}, "
            f"F1 {_fmt(at['f1'])}",
            f"- Flags {at['flagged']:,} of {xgb['n']:,} transactions "
            f"({100 * at['flagged_rate']:.2f}% of traffic)",
            f"- TP {at['tp']:,} / FP {at['fp']:,} / FN {at['fn']:,}",
        ]

    lines += [
        "",
        "## Decision thresholds",
        "",
        "| Threshold | Value | Basis |",
        "|---|---|---|",
        f"| `t_review` | {_fmt(th['review'], 6)} | Minimises "
        f"`{th['cost_fn']:.0f}*FN + {th['cost_fp']:.0f}*FP` on validation |",
        f"| `t_decline` | {_fmt(th['decline'], 6)} | First point sustaining "
        f"precision >= {th['decline_min_precision']:.2f} |",
        "",
        "Mapping to ledger postings:",
        "",
        "| Score band | Decision | Debit | Credit |",
        "|---|---|---|---|",
        "| `>= t_decline` | DECLINE | customer | FRAUD_RESERVE |",
        "| `[t_review, t_decline)` | REVIEW | customer | SUSPENSE |",
        "| `< t_review` | APPROVE | customer | merchant |",
        "",
        f"The {th['cost_fn']:.0f}:{th['cost_fp']:.0f} false-negative to "
        "false-positive cost ratio is **an assumption, not a measurement**. In a "
        "real deployment it comes from the business: chargeback cost, recovery "
        "rate, analyst-hours per review, and the lifetime cost of falsely "
        "declining a genuine customer. Substitute your own and re-run "
        "`tip_ml.threshold`.",
        "",
        "## Serving",
        "",
        "The ONNX graph contains the **model only**. Feature engineering lives in "
        "`features.py` and its Java twin, both driven by the ordered feature list "
        "in `feature_spec.json`; the Java side never hardcodes feature order. "
        "Python/Java scoring parity is asserted to 1e-5 by a build-failing test "
        "over 10,000 held-out rows.",
        "",
        "## Known limitations",
        "",
        "- Thin baseline feature set. No UID aggregates, no V-block correlation "
        "clustering, no hyperparameter search. These are a later pass behind an "
        "unchanged `feature_spec.json` contract.",
        "- No SMOTE or other synthetic oversampling: it interpolates between "
        "transactions that never coexisted, and changes score calibration without "
        "adding information. Calibration matters here because the threshold drives "
        "a ledger posting.",
        "- Trained once, offline, and frozen. There is no online learning, no "
        "feature store, and no drift retraining loop.",
        "- Missing values use an explicit sentinel fill rather than XGBoost's "
        "native missing-value handling. That is slightly worse modelling, traded "
        "for a guarantee that Python and ONNX walk identical tree paths.",
        "",
    ]
    return "\n".join(lines)


def write() -> str:
    metrics = json.loads(config.METRICS_JSON.read_text(encoding="utf-8"))
    card = render(metrics)
    config.MODEL_CARD.write_text(card, encoding="utf-8", newline="\n")
    log.info("Wrote %s", config.MODEL_CARD)
    return card


if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO, format="%(levelname)s %(message)s")
    write()
