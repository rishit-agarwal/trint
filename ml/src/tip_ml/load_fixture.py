"""Generate the k6 load-test payload fixture.

k6 sends real held-out rows rather than synthetic payloads. That is not fussiness:
the categorical encoders take a different code path for a value present in the
training frequency table than for one that misses and falls to UNSEEN. Random
payloads would exercise the miss path almost exclusively and measure a system
nobody actually runs.

    python -m tip_ml.load_fixture --rows 5000
"""

from __future__ import annotations

import argparse
import json
import logging

from . import config
from .parity_fixture import _json_value, _source_columns
from .split import load_split

log = logging.getLogger(__name__)

OUTPUT = config.REPO_ROOT / "loadtest" / "fixtures" / "load-fixture.json"


def build(n_rows: int = 5000) -> None:
    spec = json.loads(config.FEATURE_SPEC.read_text(encoding="utf-8"))
    source_cols = _source_columns(spec)

    test = load_split("test")
    # Sampled across the whole split rather than taken from the head, so the
    # load profile spans the full range of the held-out period rather than one
    # narrow slice of it.
    sample = test.sample(n=min(n_rows, len(test)), random_state=config.RANDOM_SEED)

    rows = []
    for i in range(len(sample)):
        row = sample.iloc[i]
        rows.append({"fields": {c: _json_value(row[c]) for c in source_cols}})

    OUTPUT.parent.mkdir(parents=True, exist_ok=True)
    OUTPUT.write_text(json.dumps(rows), encoding="utf-8", newline="\n")
    size_mb = OUTPUT.stat().st_size / 1e6
    log.info("Wrote %s (%d rows, %.1f MB, %d fields each)",
             OUTPUT, len(rows), size_mb, len(source_cols))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--rows", type=int, default=5000)
    args = parser.parse_args()
    logging.basicConfig(level=logging.INFO, format="%(levelname)s %(message)s")
    build(args.rows)
