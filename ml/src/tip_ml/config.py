"""Shared paths and constants.

Everything writes under the repo root so the Docker volume mount in
`docker-compose.yml` can point at `artifacts/model` directly.
"""

from __future__ import annotations

import os
from pathlib import Path

# ml/src/tip_ml/config.py -> repo root is four levels up.
REPO_ROOT = Path(__file__).resolve().parents[3]

DATA_DIR = Path(os.environ.get("TIP_DATA_DIR", REPO_ROOT / "data"))
RAW_DIR = DATA_DIR / "raw"
SPLIT_DIR = DATA_DIR / "splits"

ARTIFACT_DIR = Path(os.environ.get("TIP_ARTIFACT_DIR", REPO_ROOT / "artifacts" / "model"))
PARITY_DIR = ARTIFACT_DIR / "parity"

MODEL_ONNX = ARTIFACT_DIR / "model.onnx"
FEATURE_SPEC = ARTIFACT_DIR / "feature_spec.json"
MODEL_CARD = ARTIFACT_DIR / "model_card.md"
METRICS_JSON = ARTIFACT_DIR / "metrics.json"

PARITY_ROWS = PARITY_DIR / "rows.jsonl"
PARITY_SCORES = PARITY_DIR / "expected_scores.csv"

# Kaggle competition slug for IEEE-CIS Fraud Detection.
KAGGLE_COMPETITION = "ieee-fraud-detection"

LABEL_COL = "isFraud"
ID_COL = "TransactionID"
TIME_COL = "TransactionDT"

# Temporal split proportions (PRD 5.2). No shuffle: a random split leaks future
# information into the past and inflates every metric.
TRAIN_FRAC = 0.70
VAL_FRAC = 0.10
# Test is the remainder, 0.20, and is exactly what the replay producer streams.

# Cost ratio used for threshold selection (PRD 5.5). This is an assumption, not a
# measurement: in a real deployment it comes from the business.
COST_FN = 100.0
COST_FP = 1.0

RANDOM_SEED = 42


def ensure_dirs() -> None:
    for d in (RAW_DIR, SPLIT_DIR, ARTIFACT_DIR, PARITY_DIR):
        d.mkdir(parents=True, exist_ok=True)
