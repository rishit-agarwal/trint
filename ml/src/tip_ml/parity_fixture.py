"""Emit the Python->Java parity fixture.

This is the artefact that makes "the model is served in-process" a verified claim
rather than an assertion. It writes:

  * `parity/rows.jsonl`          - 10,000 held-out rows as **raw source fields**
  * `parity/expected_scores.csv` - the score Python produces for each

Rows are raw, not pre-assembled feature vectors, deliberately: the Java test must
exercise the feature assembler itself. Handing Java a finished tensor would test
only ONNX Runtime, and ONNX Runtime is not where the bug will be — the bug will be
a frequency-table key that formats as "1234.0" in one language and "1234" in the
other, silently routing every lookup to the UNSEEN bucket while the model happily
returns plausible-looking scores.

The formats are JSONL and CSV so the Gradle build needs no Python runtime. CI runs
the gate on the committed fixture.
"""

from __future__ import annotations

import json
import logging
import math

import joblib
import numpy as np
import pandas as pd

from . import config, features
from .split import load_split

log = logging.getLogger(__name__)

N_ROWS = 10_000


def _source_columns(spec: dict) -> list[str]:
    """Every raw column any feature reads, in a stable order."""
    cols: list[str] = []
    for f in spec["features"]:
        for key in ("source", "sources"):
            if key not in f:
                continue
            value = f[key]
            for col in ([value] if isinstance(value, str) else value):
                if col not in cols:
                    cols.append(col)
    return cols


def _json_value(v):
    """Convert a pandas cell to a JSON-safe value, mapping every flavour of
    missing to `null` so the Java side sees exactly one representation."""
    if v is None or v is pd.NaT:
        return None
    if isinstance(v, (np.floating, float)):
        f = float(v)
        return None if math.isnan(f) or math.isinf(f) else f
    if isinstance(v, (np.integer,)):
        return int(v)
    if isinstance(v, (np.bool_, bool)):
        return bool(v)
    try:
        if pd.isna(v):
            return None
    except (TypeError, ValueError):
        pass
    return str(v)


def build(n_rows: int = N_ROWS) -> dict:
    config.ensure_dirs()
    spec = json.loads(config.FEATURE_SPEC.read_text(encoding="utf-8"))
    model = joblib.load(config.ARTIFACT_DIR / "xgb.joblib")

    test_df = load_split("test")
    # Take a contiguous head rather than a random sample: it keeps the fixture
    # stable across runs and preserves the temporal ordering, so the rows are a
    # realistic slice of what the replay producer will actually stream.
    sample = test_df.head(n_rows).reset_index(drop=True)
    log.info("Building parity fixture from %d held-out rows.", len(sample))

    source_cols = _source_columns(spec)
    missing = [c for c in source_cols if c not in sample.columns]
    if missing:
        raise ValueError(f"Spec references columns absent from the test split: {missing}")

    X = features.transform(sample, spec)
    scores = model.predict_proba(X)[:, 1]

    with config.PARITY_ROWS.open("w", encoding="utf-8", newline="\n") as fh:
        for i in range(len(sample)):
            row = sample.iloc[i]
            record = {
                "transactionId": str(row[config.ID_COL]),
                "fields": {c: _json_value(row[c]) for c in source_cols},
            }
            fh.write(json.dumps(record, separators=(",", ":")) + "\n")
    log.info("Wrote %s (%d rows, %d source fields each)",
             config.PARITY_ROWS, len(sample), len(source_cols))

    pd.DataFrame({
        "transactionId": sample[config.ID_COL].astype(str),
        # Full float64 repr: rounding here would put a floor under the parity
        # tolerance that has nothing to do with the Java implementation.
        "score": [repr(float(s)) for s in scores],
    }).to_csv(config.PARITY_SCORES, index=False, lineterminator="\n")
    log.info("Wrote %s", config.PARITY_SCORES)

    # Also dump the expected feature matrix for the first few rows. When parity
    # fails, this is what turns "scores differ" into "column 17 differs".
    debug_path = config.PARITY_DIR / "expected_features_head.csv"
    pd.DataFrame(X[:20], columns=features.feature_names(spec)).to_csv(
        debug_path, index=False, lineterminator="\n")
    log.info("Wrote %s (first 20 feature vectors, for debugging parity failures)",
             debug_path)

    return {
        "rows": len(sample),
        "sourceColumns": source_cols,
        "scoreMin": float(scores.min()),
        "scoreMax": float(scores.max()),
        "scoreMean": float(scores.mean()),
    }


if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO, format="%(levelname)s %(message)s")
    summary = build()
    log.info("Fixture summary: %s", json.dumps(summary, indent=2)[:400])
