"""Offline evaluation metrics.

Deliberately absent: **accuracy**. Not as a secondary metric, not in a debug
print. At a 3.5% base rate a model that predicts "never fraud" scores 96.5%, and
putting that number anywhere invites the reader to anchor on it. There is no
`accuracy` key in the output dict and there should never be one.

ROC-AUC is computed but explicitly demoted: with 96.5% negatives, the false
positive rate denominator is enormous, so ROC-AUC stays flatteringly high even
for a model whose review queue is mostly noise. PR-AUC is the headline because it
conditions on the positive class, which is the class anyone cares about here.
"""

from __future__ import annotations

import logging
from typing import Any

import numpy as np
from sklearn.metrics import (
    average_precision_score,
    brier_score_loss,
    precision_recall_curve,
    roc_auc_score,
)

log = logging.getLogger(__name__)

PRECISION_TARGETS = (0.50, 0.90)
K_VALUES = (100, 500, 1000)


def recall_at_precision(y_true: np.ndarray, scores: np.ndarray,
                        target_precision: float) -> dict[str, float]:
    """Best achievable recall while holding precision at or above the target.

    This is the question a fraud team actually asks: "if I can only tolerate one
    false positive per genuine catch, how much fraud do I still find?"
    """
    precision, recall, thresholds = precision_recall_curve(y_true, scores)
    # precision_recall_curve returns len(thresholds) == len(precision) - 1; the
    # final point is (recall=0, precision=1) with no corresponding threshold.
    ok = precision[:-1] >= target_precision
    if not ok.any():
        return {"recall": 0.0, "threshold": float("nan"), "precision": float("nan")}
    # Mask with -1 rather than multiplying by the boolean: if every qualifying
    # point happened to have recall 0.0, `argmax(recall * ok)` would return index
    # 0, which need not satisfy the precision floor at all -- and we would report
    # a recall that does not meet the target we were asked about.
    masked = np.where(ok, recall[:-1], -1.0)
    idx = int(np.argmax(masked))
    return {
        "recall": float(recall[idx]),
        "threshold": float(thresholds[idx]),
        "precision": float(precision[idx]),
    }


def precision_at_k(y_true: np.ndarray, scores: np.ndarray, k: int) -> float:
    """Precision among the k highest-scored transactions.

    This is the review-queue framing: an analyst team has capacity for k cases a
    day, and this is the fraction of that queue that is worth their time.
    """
    k = min(k, len(scores))
    top = np.argsort(scores)[::-1][:k]
    return float(y_true[top].mean())


def precision_recall_at_threshold(y_true: np.ndarray, scores: np.ndarray,
                                  threshold: float) -> dict[str, float]:
    pred = scores >= threshold
    tp = int(np.sum(pred & (y_true == 1)))
    fp = int(np.sum(pred & (y_true == 0)))
    fn = int(np.sum(~pred & (y_true == 1)))
    precision = tp / (tp + fp) if (tp + fp) else 0.0
    recall = tp / (tp + fn) if (tp + fn) else 0.0
    f1 = 2 * precision * recall / (precision + recall) if (precision + recall) else 0.0
    return {
        "threshold": float(threshold),
        "precision": precision,
        "recall": recall,
        "f1": f1,
        "tp": tp, "fp": fp, "fn": fn,
        "flagged": int(pred.sum()),
        "flagged_rate": float(pred.mean()),
    }


def calibration_bins(y_true: np.ndarray, scores: np.ndarray,
                     n_bins: int = 10) -> list[dict[str, float]]:
    """Reliability curve: predicted probability vs. observed frequency per bin.

    Calibration matters here beyond the usual reasons: the threshold drives a
    ledger posting, so a miscalibrated score does not just rank badly, it moves
    money into the wrong account.
    """
    edges = np.linspace(0.0, 1.0, n_bins + 1)
    out = []
    for i in range(n_bins):
        lo, hi = edges[i], edges[i + 1]
        mask = (scores >= lo) & (scores < hi if i < n_bins - 1 else scores <= hi)
        if not mask.any():
            continue
        out.append({
            "bin_lower": float(lo),
            "bin_upper": float(hi),
            "count": int(mask.sum()),
            "mean_predicted": float(scores[mask].mean()),
            "observed_rate": float(y_true[mask].mean()),
        })
    return out


def evaluate(y_true: np.ndarray, scores: np.ndarray,
             threshold: float | None = None,
             label: str = "model") -> dict[str, Any]:
    y_true = np.asarray(y_true).astype(int)
    scores = np.asarray(scores).astype(float)

    result: dict[str, Any] = {
        "label": label,
        "n": int(len(y_true)),
        "n_positive": int(y_true.sum()),
        "base_rate": float(y_true.mean()),
        # Headline metric.
        "pr_auc": float(average_precision_score(y_true, scores)),
        # Reported, but demoted. See the module docstring.
        "roc_auc_demoted": float(roc_auc_score(y_true, scores)),
        "brier": float(brier_score_loss(y_true, scores)),
        "recall_at_precision": {
            f"{t:.2f}": recall_at_precision(y_true, scores, t)
            for t in PRECISION_TARGETS
        },
        "precision_at_k": {
            str(k): precision_at_k(y_true, scores, k) for k in K_VALUES
        },
        "calibration": calibration_bins(y_true, scores),
    }

    if threshold is not None:
        result["at_threshold"] = precision_recall_at_threshold(y_true, scores, threshold)

    return result


def log_summary(result: dict[str, Any]) -> None:
    log.info("--- %s (n=%d, %d positive, base rate %.3f%%) ---",
             result["label"], result["n"], result["n_positive"],
             100 * result["base_rate"])
    log.info("PR-AUC          %.4f   <- headline", result["pr_auc"])
    log.info("Brier           %.5f", result["brier"])
    log.info("ROC-AUC         %.4f   (demoted; flatters at this base rate)",
             result["roc_auc_demoted"])
    for target, v in result["recall_at_precision"].items():
        log.info("recall @ P>=%s  %.4f  (threshold %.4f)",
                 target, v["recall"], v["threshold"])
    for k, v in result["precision_at_k"].items():
        log.info("precision @ k=%-4s %.4f", k, v)
    if "at_threshold" in result:
        t = result["at_threshold"]
        log.info("at threshold %.4f: precision %.4f recall %.4f, flags %.3f%% of traffic",
                 t["threshold"], t["precision"], t["recall"], 100 * t["flagged_rate"])
