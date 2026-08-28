"""Train the thin baseline: logistic regression, then XGBoost.

The LR baseline is not decoration. If the gradient-boosted model cannot beat a
scaled L2 logistic regression convincingly on PR-AUC, something is wrong with the
features, the split, or the label — and finding that out costs thirty seconds
here versus a week of confusion later.

Class imbalance is handled by reweighting (`scale_pos_weight`, `class_weight`),
**not SMOTE**. Synthetic oversampling on a temporally-split fraud dataset
interpolates between transactions that never coexisted, and the usual
implementations are trivially misapplied across the split boundary. More to the
point: resampling changes score calibration without adding information, and
calibration matters here because the threshold drives a ledger posting.

No hyperparameter search yet. This is the thin baseline whose job is to lock the
Python->Java serving contract; Optuna, UID aggregates and V-block clustering are a
later pass behind an unchanged `feature_spec.json`.
"""

from __future__ import annotations

import json
import logging
import math
import subprocess
from datetime import datetime, timezone
from typing import Any

import joblib
import numpy as np
from sklearn.linear_model import LogisticRegression
from sklearn.preprocessing import StandardScaler
from xgboost import XGBClassifier

from . import config, evaluate, features, threshold
from .split import load_split

log = logging.getLogger(__name__)

XGB_PARAMS: dict[str, Any] = {
    "tree_method": "hist",
    # Deliberately high. This is a ceiling, not a target: early_stopping_rounds
    # below decides where training actually ends. The first real run capped out
    # at 399/400 with validation AUC-PR still rising, which meant the cap was
    # choosing the model rather than the validation curve.
    "n_estimators": 3000,
    "max_depth": 6,
    "learning_rate": 0.05,
    "subsample": 0.8,
    "colsample_bytree": 0.8,
    "min_child_weight": 5,
    "reg_lambda": 1.0,
    "eval_metric": "aucpr",
    "early_stopping_rounds": 40,
    "random_state": config.RANDOM_SEED,
    "n_jobs": -1,
    # No NaNs reach the model (see features.py), but pin the sentinel anyway so
    # the exported ONNX tree metadata is unambiguous.
    "missing": np.nan,
}


def git_sha() -> str:
    try:
        return subprocess.check_output(
            ["git", "rev-parse", "--short", "HEAD"],
            cwd=config.REPO_ROOT, text=True, stderr=subprocess.DEVNULL,
        ).strip()
    except Exception:
        return "unknown"


def train(splits: dict[str, Any] | None = None,
          synthetic: bool = False) -> dict[str, Any]:
    """Train, evaluate and persist. Pass `splits` to bypass the on-disk parquet
    files, which is how synthetic mode produces a real contract before the
    Kaggle data exists."""
    config.ensure_dirs()

    if splits is None:
        log.info("Loading splits...")
        splits = {name: load_split(name) for name in ("train", "val", "test")}
    train_df, val_df, test_df = splits["train"], splits["val"], splits["test"]

    y_train = train_df[config.LABEL_COL].to_numpy(int)
    y_val = val_df[config.LABEL_COL].to_numpy(int)
    y_test = test_df[config.LABEL_COL].to_numpy(int)

    # --- Fit the feature spec on TRAIN ONLY, then apply everywhere. ---
    log.info("Fitting feature spec on train split...")
    spec = features.fit(train_df)
    log.info("Spec has %d features.", spec["nFeatures"])

    X_train = features.transform(train_df, spec)
    X_val = features.transform(val_df, spec)
    X_test = features.transform(test_df, spec)

    pos = int(y_train.sum())
    neg = int(len(y_train) - pos)
    scale_pos_weight = neg / max(pos, 1)
    log.info("Train imbalance: %d neg / %d pos -> scale_pos_weight=%.2f",
             neg, pos, scale_pos_weight)

    # --- Baseline: logistic regression ---
    log.info("Training logistic regression baseline...")
    scaler = StandardScaler().fit(X_train)
    lr = LogisticRegression(
        # l1_ratio=0 is L2, expressed the way sklearn >= 1.8 wants it; `penalty`
        # is deprecated and `n_jobs` no longer has any effect here.
        l1_ratio=0.0, C=1.0, class_weight="balanced",
        max_iter=1000, random_state=config.RANDOM_SEED,
    )
    lr.fit(scaler.transform(X_train), y_train)
    lr_test_scores = lr.predict_proba(scaler.transform(X_test))[:, 1]
    lr_result = evaluate.evaluate(y_test, lr_test_scores, label="logistic-regression (test)")
    evaluate.log_summary(lr_result)

    # --- Primary: XGBoost ---
    log.info("Training XGBoost...")
    xgb = XGBClassifier(scale_pos_weight=scale_pos_weight, **XGB_PARAMS)
    xgb.fit(X_train, y_train, eval_set=[(X_val, y_val)], verbose=50)
    log.info("Best iteration: %s", getattr(xgb, "best_iteration", "n/a"))

    val_scores = xgb.predict_proba(X_val)[:, 1]
    test_scores = xgb.predict_proba(X_test)[:, 1]

    # --- Thresholds from VALIDATION, never from test. ---
    thresholds = threshold.select(y_val, val_scores)

    xgb_val_result = evaluate.evaluate(
        y_val, val_scores, threshold=thresholds["review"], label="xgboost (val)")
    xgb_result = evaluate.evaluate(
        y_test, test_scores, threshold=thresholds["review"], label="xgboost (test)")
    evaluate.log_summary(xgb_result)

    lift = xgb_result["pr_auc"] / max(lr_result["pr_auc"], 1e-9)
    log.info("XGBoost PR-AUC is %.2fx the LR baseline.", lift)
    if xgb_result["pr_auc"] <= lr_result["pr_auc"]:
        log.error(
            "XGBoost did NOT beat the logistic-regression baseline (%.4f vs %.4f). "
            "Stop and diagnose before proceeding: this usually means a broken "
            "feature, a leaked or mis-joined label, or a split boundary error.",
            xgb_result["pr_auc"], lr_result["pr_auc"],
        )

    # --- Persist ---
    spec["thresholds"] = {"review": thresholds["review"], "decline": thresholds["decline"]}
    prefix = "synthetic" if synthetic else "xgb-thin"
    spec["modelVersion"] = f"{prefix}-{datetime.now(timezone.utc):%Y%m%d}-{git_sha()}"
    spec["gitSha"] = git_sha()
    spec["trainedAt"] = datetime.now(timezone.utc).isoformat()
    # Stamped so a synthetic model can never be mistaken for a real one, nor its
    # metrics quoted in the README.
    spec["synthetic"] = bool(synthetic)
    spec["dataset"] = "synthetic" if synthetic else config.KAGGLE_COMPETITION

    config.FEATURE_SPEC.write_text(json.dumps(spec, indent=2), encoding="utf-8", newline="\n")
    log.info("Wrote %s", config.FEATURE_SPEC)

    joblib.dump(xgb, config.ARTIFACT_DIR / "xgb.joblib")
    joblib.dump({"scaler": scaler, "model": lr}, config.ARTIFACT_DIR / "lr.joblib")

    metrics = {
        "modelVersion": spec["modelVersion"],
        "gitSha": spec["gitSha"],
        "trainedAt": spec["trainedAt"],
        "synthetic": bool(synthetic),
        "dataset": spec["dataset"],
        "thresholds": thresholds,
        "scale_pos_weight": scale_pos_weight,
        # NaN is not valid JSON, and `missing` is deliberately NaN.
        "xgb_params": {
            k: (None if isinstance(v, float) and math.isnan(v) else v)
            for k, v in XGB_PARAMS.items()
        },
        "best_iteration": int(getattr(xgb, "best_iteration", 0) or 0),
        "splits": {"train": len(train_df), "val": len(val_df), "test": len(test_df)},
        "baseline_lr_test": lr_result,
        "xgboost_val": xgb_val_result,
        "xgboost_test": xgb_result,
        "pr_auc_lift_over_baseline": lift,
    }
    config.METRICS_JSON.write_text(json.dumps(metrics, indent=2, default=float),
                                   encoding="utf-8", newline="\n")
    log.info("Wrote %s", config.METRICS_JSON)

    return metrics


if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO, format="%(levelname)s %(message)s")
    train()
