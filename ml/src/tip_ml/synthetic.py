"""Synthetic IEEE-CIS-shaped data.

This exists so the entire downstream build -- Java feature assembler, ONNX
serving, the parity gate, the replay producer -- can be developed and tested
against a real `model.onnx` and a real `feature_spec.json` before the Kaggle
download is available. The contract is identical; only the numbers are fake.

Every artefact produced from synthetic data is stamped `"synthetic": true` in
`feature_spec.json` and the model card, so a synthetic model can never be
mistaken for a real one or have its metrics quoted in the README.
"""

from __future__ import annotations

import numpy as np
import pandas as pd

from . import features

COLUMN_ORDER_NOTE = (
    "Column names and dtypes mirror the real dataset. In particular card1/card2/"
    "card3/card5/addr1/addr2 are float64 with embedded NaN, exactly as pandas "
    "reads them from the real CSV, because that is what makes canonical key "
    "formatting non-trivial."
)


def make_frame(n: int, seed: int = 0, start_dt: int = 86_400) -> pd.DataFrame:
    rng = np.random.default_rng(seed)

    data: dict[str, object] = {
        "TransactionID": np.arange(n) + 1,
        "TransactionDT": start_dt + np.cumsum(rng.integers(1, 300, n)),
        "TransactionAmt": np.round(rng.gamma(2.0, 45.0, n), 3),
        "ProductCD": rng.choice(["W", "C", "R", "H", "S"], n,
                                p=[0.74, 0.11, 0.06, 0.05, 0.04]),
        "P_emaildomain": rng.choice(
            ["gmail.com", "yahoo.com", "hotmail.com", "anonymous.com",
             "aol.com", "comcast.net", "icloud.com", None], n,
            p=[0.38, 0.19, 0.12, 0.08, 0.05, 0.04, 0.04, 0.10]),
        "R_emaildomain": rng.choice(
            ["gmail.com", "yahoo.com", "hotmail.com", "anonymous.com", None], n,
            p=[0.22, 0.10, 0.07, 0.05, 0.56]),
        "DeviceType": rng.choice(["desktop", "mobile", None], n, p=[0.18, 0.14, 0.68]),
        "DeviceInfo": rng.choice(
            ["Windows", "iOS Device", "MacOS", "Trident/7.0", None], n,
            p=[0.12, 0.08, 0.04, 0.03, 0.73]),
        "card4": rng.choice(["visa", "mastercard", "discover", "american express", None],
                            n, p=[0.65, 0.31, 0.02, 0.015, 0.005]),
        "card6": rng.choice(["debit", "credit", None], n, p=[0.74, 0.25, 0.01]),
    }

    for col, hi, null_rate in (("card1", 18000, 0.0), ("card2", 600, 0.015),
                               ("card3", 231, 0.003), ("card5", 240, 0.007),
                               ("addr1", 540, 0.11), ("addr2", 102, 0.11)):
        vals = rng.integers(1, hi, n).astype("float64")
        if null_rate:
            vals[rng.random(n) < null_rate] = np.nan
        data[col] = vals

    for col in features.COUNT_COLS:
        data[col] = rng.poisson(1.8, n).astype("float64")
    for col in features.DELTA_COLS:
        vals = rng.integers(0, 640, n).astype("float64")
        vals[rng.random(n) < 0.35] = np.nan
        data[col] = vals

    df = pd.DataFrame(data)

    # A learnable signal, so the model is not pure noise and the LR-vs-XGBoost
    # comparison exercises real code paths. Amount, an anonymous email, and a
    # high C1 all push risk up.
    amt = df["TransactionAmt"].to_numpy()
    logit = (
        -3.6
        + 0.9 * (np.log1p(amt) - np.log1p(amt).mean()) / np.log1p(amt).std()
        + 1.4 * (df["P_emaildomain"].fillna("na").to_numpy() == "anonymous.com")
        + 0.55 * (df["C1"].to_numpy() > 4)
        + 0.4 * (df["ProductCD"].to_numpy() == "C")
    )
    p = 1.0 / (1.0 + np.exp(-logit))
    df["isFraud"] = (rng.random(n) < p).astype(int)
    return df


def make_splits(n: int = 60_000, seed: int = 0) -> dict[str, pd.DataFrame]:
    """Produce train/val/test frames that are already temporally ordered."""
    df = make_frame(n, seed=seed)
    df = df.sort_values("TransactionDT", kind="mergesort").reset_index(drop=True)
    train_end = int(n * 0.70)
    val_end = int(n * 0.80)
    return {
        "train": df.iloc[:train_end].reset_index(drop=True),
        "val": df.iloc[train_end:val_end].reset_index(drop=True),
        "test": df.iloc[val_end:].reset_index(drop=True),
    }
