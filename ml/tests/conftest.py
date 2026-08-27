"""Synthetic IEEE-CIS-shaped data, so the feature contract can be tested without
a 1.2 GB download. The column names and dtypes mirror the real dataset: `card1`
etc. arrive as float64 because the real column contains NaN, which is exactly the
condition that makes canonical key formatting non-trivial.
"""

from __future__ import annotations

import numpy as np
import pandas as pd
import pytest

from tip_ml import features


@pytest.fixture
def rng() -> np.random.Generator:
    return np.random.default_rng(1234)


def _make_frame(n: int, rng: np.random.Generator, start_dt: int = 86_400) -> pd.DataFrame:
    data = {
        "TransactionID": np.arange(n) + 1,
        # Monotonic, like the real column: a seconds offset from an unknown epoch.
        "TransactionDT": start_dt + np.arange(n) * 137,
        "TransactionAmt": np.round(rng.gamma(2.0, 40.0, n), 3),
        "ProductCD": rng.choice(["W", "C", "R", "H", "S"], n),
        "P_emaildomain": rng.choice(
            ["gmail.com", "yahoo.com", "hotmail.com", "anonymous.com", None], n),
        "R_emaildomain": rng.choice(
            ["gmail.com", "yahoo.com", "icloud.com", None], n),
        "DeviceType": rng.choice(["desktop", "mobile", None], n),
        "DeviceInfo": rng.choice(["Windows", "iOS Device", "MacOS", None], n),
        "card4": rng.choice(["visa", "mastercard", "discover", None], n),
        "card6": rng.choice(["debit", "credit", None], n),
    }
    # Float dtype with embedded NaN, as pandas reads the real CSV.
    for col, hi in (("card1", 20000), ("card2", 600), ("card3", 200),
                    ("card5", 240), ("addr1", 500), ("addr2", 100)):
        vals = rng.integers(1, hi, n).astype("float64")
        vals[rng.random(n) < 0.08] = np.nan
        data[col] = vals

    for col in features.COUNT_COLS:
        data[col] = rng.integers(0, 20, n).astype("float64")
    for col in features.DELTA_COLS:
        vals = rng.integers(0, 400, n).astype("float64")
        vals[rng.random(n) < 0.15] = np.nan
        data[col] = vals

    df = pd.DataFrame(data)
    # Label correlates weakly with amount so a model can learn something.
    p = 1.0 / (1.0 + np.exp(-(df["TransactionAmt"].to_numpy() / 200.0 - 2.0)))
    df["isFraud"] = (rng.random(n) < p * 0.25).astype(int)
    return df


@pytest.fixture
def train_df(rng: np.random.Generator) -> pd.DataFrame:
    return _make_frame(2000, rng, start_dt=86_400)


@pytest.fixture
def test_df(rng: np.random.Generator) -> pd.DataFrame:
    # Later in time than train_df, as a temporal split guarantees.
    return _make_frame(500, rng, start_dt=86_400 + 2000 * 137)


@pytest.fixture
def spec(train_df: pd.DataFrame) -> dict:
    return features.fit(train_df)
