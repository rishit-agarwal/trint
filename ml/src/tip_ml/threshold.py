"""Decision-threshold selection.

Two thresholds drive the three-way decision the ledger posts against:

    score >= t_decline              -> DECLINE  (debit customer, credit FRAUD_RESERVE)
    t_review <= score < t_decline   -> REVIEW   (debit customer, credit SUSPENSE)
    score <  t_review               -> APPROVE  (debit customer, credit merchant)

`t_review` is chosen by expected cost, `cost = C_fn*FN + C_fp*FP` with a 100:1
ratio. **That ratio is an assumption, not a measurement.** In a real deployment it
comes from the business — chargeback cost, recovery rate, the analyst-hours a
review consumes, and the customer-lifetime cost of a false decline. It is stated
here so a reader can substitute their own numbers, not because 100:1 was derived.

`t_decline` is chosen for precision instead: automatically declining a genuine
customer is a materially worse outcome than queueing them for review, so the
decline gate only opens where the model is reliably right.

Selection happens on the **validation** split. Using the test split would leak the
held-out data into a parameter, which is precisely what the temporal split exists
to prevent.
"""

from __future__ import annotations

import logging

import numpy as np
from sklearn.metrics import precision_recall_curve

from . import config

log = logging.getLogger(__name__)

# Precision the model must sustain before it is allowed to decline automatically.
DECLINE_MIN_PRECISION = 0.90


def expected_cost(y_true: np.ndarray, scores: np.ndarray, threshold: float,
                  c_fn: float = config.COST_FN,
                  c_fp: float = config.COST_FP) -> float:
    pred = scores >= threshold
    fn = float(np.sum(~pred & (y_true == 1)))
    fp = float(np.sum(pred & (y_true == 0)))
    return c_fn * fn + c_fp * fp


def select(y_true: np.ndarray, scores: np.ndarray,
           c_fn: float = config.COST_FN,
           c_fp: float = config.COST_FP,
           decline_min_precision: float = DECLINE_MIN_PRECISION) -> dict[str, float]:
    y_true = np.asarray(y_true).astype(int)
    scores = np.asarray(scores).astype(float)

    # A split with no positives cannot inform a threshold, and sklearn does not
    # stop you: precision_recall_curve merely warns and select() would return a
    # confident-looking number derived from nothing. These thresholds drive real
    # ledger postings, so refuse rather than emit a fabricated one.
    positives = int(y_true.sum())
    if positives == 0:
        raise ValueError(
            "Cannot select thresholds: the split contains no positive labels. "
            "Any threshold derived from it would be arbitrary, and these "
            "thresholds decide ledger postings. Check the split boundaries."
        )
    if positives < 30:
        log.warning(
            "Only %d positive labels in the threshold-selection split. The "
            "chosen thresholds will be unstable; treat them as provisional.",
            positives,
        )

    precision, _recall, thresholds = precision_recall_curve(y_true, scores)
    if len(thresholds) == 0:
        raise ValueError("Degenerate scores: precision_recall_curve produced no thresholds.")

    # Evaluate cost on the PR curve's own threshold set. Those are exactly the
    # points where the confusion matrix changes, so a finer grid would only
    # re-evaluate identical splits.
    costs = np.array([expected_cost(y_true, scores, t, c_fn, c_fp) for t in thresholds])
    t_review = float(thresholds[int(np.argmin(costs))])

    # Lowest threshold that still meets the precision bar; falls back to the
    # most conservative available point if the model never gets there.
    eligible = np.where(precision[:-1] >= decline_min_precision)[0]
    if len(eligible) == 0:
        t_decline = float(thresholds[-1])
        log.warning(
            "Model never reaches precision %.2f on validation; t_decline pinned to "
            "the maximum threshold %.4f, which will decline almost nothing. Treat "
            "DECLINE as effectively disabled until the model improves.",
            decline_min_precision, t_decline,
        )
    else:
        t_decline = float(thresholds[int(eligible[0])])

    # The bands must not invert, or REVIEW becomes an empty range.
    if t_decline < t_review:
        log.warning(
            "t_decline (%.4f) fell below t_review (%.4f); clamping them equal, which "
            "collapses the REVIEW band.", t_decline, t_review,
        )
        t_decline = t_review

    result = {
        "review": t_review,
        "decline": t_decline,
        "cost_fn": float(c_fn),
        "cost_fp": float(c_fp),
        "decline_min_precision": float(decline_min_precision),
        "expected_cost_at_review": float(expected_cost(y_true, scores, t_review, c_fn, c_fp)),
    }

    log.info("t_review  = %.6f  (cost-optimal at %.0f:%.0f FN:FP)",
             t_review, c_fn, c_fp)
    log.info("t_decline = %.6f  (first point with precision >= %.2f)",
             t_decline, decline_min_precision)
    return result


def decide(score: float, thresholds: dict[str, float]) -> str:
    """Reference implementation of the decision rule, mirrored in Java."""
    if score >= thresholds["decline"]:
        return "DECLINE"
    if score >= thresholds["review"]:
        return "REVIEW"
    return "APPROVE"
