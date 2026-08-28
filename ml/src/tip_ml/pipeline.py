"""One command to produce every model artefact.

    python -m tip_ml.pipeline              # real IEEE-CIS data
    python -m tip_ml.pipeline --synthetic  # generated data, same contract

Synthetic mode exists so the Java side -- feature assembler, ONNX serving, the
parity gate, the replay producer -- can be built and tested against a genuine
`model.onnx` and `feature_spec.json` before the Kaggle download is available.
Artefacts are stamped `"synthetic": true` so they can never be mistaken for real
ones.

Outputs, all under `artifacts/model/`:

    model.onnx                      the frozen model, mounted read-only by the scorer
    feature_spec.json               ordered features, encoders, thresholds, ONNX I/O
    metrics.json                    every measured number
    model_card.md                   generated from metrics.json
    parity/rows.jsonl               10k held-out rows as raw source fields
    parity/expected_scores.csv      what Python scores them
"""

from __future__ import annotations

import argparse
import logging

from . import config, data, export_onnx, model_card, parity_fixture, synthetic, train
from .split import write_splits

log = logging.getLogger(__name__)


def run(use_synthetic: bool = False, n_synthetic: int = 60_000,
        parity_rows: int = parity_fixture.N_ROWS) -> None:
    config.ensure_dirs()

    if use_synthetic:
        log.info("=== Synthetic mode: generating %d rows ===", n_synthetic)
        splits = synthetic.make_splits(n_synthetic)
        # Persist them so parity_fixture and any later step can load the same
        # test split rather than regenerating and drifting.
        write_splits(splits)
    else:
        log.info("=== Step 1/5: download, join, temporal split ===")
        # Downloading here rather than making the caller run tip_ml.data first:
        # download() is a no-op once the raw files are present, so this stays
        # cheap on re-runs and the module docstring's "one command" is true.
        data.download()
        write_splits()
        splits = None

    log.info("=== Step 2/5: train ===")
    train.train(splits=splits, synthetic=use_synthetic)

    log.info("=== Step 3/5: export ONNX ===")
    export_onnx.export()

    log.info("=== Step 4/5: parity fixture ===")
    parity_fixture.build(parity_rows)

    log.info("=== Step 5/5: model card ===")
    model_card.write()

    log.info("Done. Artefacts in %s", config.ARTIFACT_DIR)
    if use_synthetic:
        log.warning(
            "These artefacts are SYNTHETIC. Do not quote their metrics anywhere. "
            "Re-run without --synthetic once the IEEE-CIS data is available."
        )


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--synthetic", action="store_true",
                        help="Generate data instead of using IEEE-CIS. Same contract, fake numbers.")
    parser.add_argument("--n-synthetic", type=int, default=60_000,
                        help="Rows to generate in synthetic mode (default: 60000).")
    parser.add_argument("--parity-rows", type=int, default=parity_fixture.N_ROWS,
                        help="Rows in the parity fixture (default: 10000).")
    args = parser.parse_args()

    logging.basicConfig(level=logging.INFO, format="%(levelname)-7s %(message)s")
    run(use_synthetic=args.synthetic, n_synthetic=args.n_synthetic,
        parity_rows=args.parity_rows)


if __name__ == "__main__":
    main()
