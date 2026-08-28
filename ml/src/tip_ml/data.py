"""Download and assemble the IEEE-CIS Fraud Detection dataset.

Only the labelled `train_*` files are used. The competition's `test_*` files have
no labels, so they are useless for measuring anything; our held-out set is the
final 20% of the labelled data by time (see `split.py`).
"""

from __future__ import annotations

import logging
import zipfile

import pandas as pd

from . import config

log = logging.getLogger(__name__)

TRANSACTION_FILE = "train_transaction.csv"
IDENTITY_FILE = "train_identity.csv"
JOINED_PARQUET = "joined.parquet"


def download() -> None:
    """Fetch the competition archive via the Kaggle API.

    Requires `~/.kaggle/kaggle.json` AND acceptance of the competition rules in a
    browser. Without the rules acceptance the API returns 403 with a message that
    does not mention rules, which is a confusing five minutes if you hit it.
    """
    config.ensure_dirs()
    target = config.RAW_DIR / TRANSACTION_FILE
    if target.exists():
        log.info("Raw data already present at %s, skipping download.", target)
        return

    # Imported lazily via the helper: the kaggle package authenticates at import
    # time and throws if credentials are absent, which would break every other
    # command in this package including those that never touch Kaggle.
    from .kaggle_auth import build_api

    api, source = build_api()
    log.info("Kaggle credentials from %s", source)

    log.info("Downloading %s (~1.2 GB)...", config.KAGGLE_COMPETITION)
    api.competition_download_files(
        config.KAGGLE_COMPETITION, path=str(config.RAW_DIR), quiet=False
    )

    archive = config.RAW_DIR / f"{config.KAGGLE_COMPETITION}.zip"
    log.info("Extracting %s", archive)
    with zipfile.ZipFile(archive) as zf:
        for member in (TRANSACTION_FILE, IDENTITY_FILE):
            zf.extract(member, path=config.RAW_DIR)
    archive.unlink()
    log.info("Raw data ready in %s", config.RAW_DIR)


def load_joined(force: bool = False) -> pd.DataFrame:
    """Join transactions with identity on TransactionID and cache as Parquet.

    A LEFT join, deliberately: identity data is present for only ~24% of
    transactions, and that absence is signal rather than a defect. Dropping the
    unmatched rows would discard three-quarters of the dataset and bias what
    remains towards a population that is not representative.
    """
    config.ensure_dirs()
    cached = config.RAW_DIR / JOINED_PARQUET
    if cached.exists() and not force:
        log.info("Loading cached join from %s", cached)
        return pd.read_parquet(cached)

    tx_path = config.RAW_DIR / TRANSACTION_FILE
    if not tx_path.exists():
        raise FileNotFoundError(
            f"{tx_path} not found. Run `python -m tip_ml.data` to download it, "
            "after placing kaggle.json in ~/.kaggle and accepting the competition "
            "rules at https://www.kaggle.com/c/ieee-fraud-detection/rules"
        )

    log.info("Reading %s", tx_path)
    tx = pd.read_csv(tx_path)
    log.info("Reading %s", config.RAW_DIR / IDENTITY_FILE)
    ident = pd.read_csv(config.RAW_DIR / IDENTITY_FILE)

    df = tx.merge(ident, on=config.ID_COL, how="left")
    log.info(
        "Joined: %d rows x %d columns, %d positives (%.3f%%), identity match %.1f%%",
        len(df), df.shape[1], int(df[config.LABEL_COL].sum()),
        100.0 * df[config.LABEL_COL].mean(),
        100.0 * len(ident) / len(tx),
    )

    df.to_parquet(cached, index=False)
    log.info("Cached join to %s", cached)
    return df


if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO, format="%(levelname)s %(message)s")
    download()
    load_joined()
