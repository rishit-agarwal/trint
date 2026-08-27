"""Temporal train / validation / test split.

`TransactionDT` is a seconds offset from an unspecified reference datetime. The
absolute epoch is unknown and does not matter: it is monotonic, so it totally
orders the transactions, which is all a temporal split needs.

Sort ascending, then cut 70 / 10 / 20. No shuffle, no k-fold on the time axis.
A random split lets the model see transactions that happened *after* the ones it
is evaluated on, which inflates every metric — this is the single most common
failure in fraud-detection portfolio projects, and avoiding it is itself a signal.

The final 20% is never touched during training or threshold selection, and is
exactly what `replay-producer` streams through the pipeline.
"""

from __future__ import annotations

import logging

import pandas as pd

from . import config
from .data import load_joined

log = logging.getLogger(__name__)

SPLITS = ("train", "val", "test")


def make_splits(df: pd.DataFrame | None = None) -> dict[str, pd.DataFrame]:
    if df is None:
        df = load_joined()

    df = df.sort_values(config.TIME_COL, kind="mergesort").reset_index(drop=True)

    n = len(df)
    train_end = int(n * config.TRAIN_FRAC)
    val_end = int(n * (config.TRAIN_FRAC + config.VAL_FRAC))

    out = {
        "train": df.iloc[:train_end],
        "val": df.iloc[train_end:val_end],
        "test": df.iloc[val_end:],
    }

    for name, part in out.items():
        log.info(
            "%-5s n=%7d  positives=%6d (%.3f%%)  TransactionDT %d..%d",
            name, len(part), int(part[config.LABEL_COL].sum()),
            100.0 * part[config.LABEL_COL].mean(),
            int(part[config.TIME_COL].min()), int(part[config.TIME_COL].max()),
        )

    # The boundaries must not overlap in time, or the split is not temporal.
    assert out["train"][config.TIME_COL].max() <= out["val"][config.TIME_COL].min()
    assert out["val"][config.TIME_COL].max() <= out["test"][config.TIME_COL].min()

    return out


def write_splits(splits: dict[str, pd.DataFrame] | None = None) -> None:
    config.ensure_dirs()
    if splits is None:
        splits = make_splits()
    for name, part in splits.items():
        path = config.SPLIT_DIR / f"{name}.parquet"
        part.to_parquet(path, index=False)
        log.info("Wrote %s (%d rows)", path, len(part))


def load_split(name: str) -> pd.DataFrame:
    if name not in SPLITS:
        raise ValueError(f"Unknown split {name!r}, expected one of {SPLITS}")
    path = config.SPLIT_DIR / f"{name}.parquet"
    if not path.exists():
        raise FileNotFoundError(
            f"{path} not found. Run `python -m tip_ml.split` first."
        )
    return pd.read_parquet(path)


if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO, format="%(levelname)s %(message)s")
    write_splits()
