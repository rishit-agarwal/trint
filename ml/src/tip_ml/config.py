"""Shared paths, constants, and environment loading.

Everything writes under the repo root so the Docker volume mount in
`docker-compose.yml` can point at `artifacts/model` directly.

Importing this module loads the repo-root `.env` into the process environment.
Credentials therefore live in one gitignored file at the project root rather than
in `~/.kaggle/kaggle.json`, which keeps the project self-contained and means the
same file feeds Docker Compose (which reads a root `.env` natively). Real
environment variables always win over `.env`, so CI can inject secrets without
the file existing at all.
"""

from __future__ import annotations

import os
from pathlib import Path

# ml/src/tip_ml/config.py -> repo root is four levels up.
REPO_ROOT = Path(__file__).resolve().parents[3]

ENV_FILE = REPO_ROOT / ".env"
ENV_EXAMPLE = REPO_ROOT / ".env.example"


def load_env() -> bool:
    """Load the repo-root `.env` if present. Returns whether it was found.

    `override=False` so an explicitly exported variable beats the file -- that is
    what makes CI and one-off overrides work without editing anything.
    """
    if not ENV_FILE.exists():
        return False
    try:
        from dotenv import load_dotenv
    except ImportError:  # pragma: no cover - dotenv is a declared dependency
        return False
    load_dotenv(ENV_FILE, override=False)
    return True


ENV_LOADED = load_env()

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
