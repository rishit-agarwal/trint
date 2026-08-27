"""
Feature engineering for the thin baseline fraud model.

The constraint that shapes this entire module: every transform here must be
reproducible in Java from `feature_spec.json` alone. That rules out sklearn
``ColumnTransformer`` / ``Pipeline`` objects, whose behaviour lives in pickled
Python state the JVM cannot read. Instead each feature is one entry in an ordered
spec naming a closed-set operation, its source column(s), and any fitted parameters.

Consequences worth stating explicitly, because they are load-bearing:

1. The ONNX graph contains the **model only**. Preprocessing is this file plus its
   Java twin (``FeatureAssembler``). If preprocessing were inside the ONNX graph,
   the Java side would be a black box and a feature-order bug would be invisible.
2. Feature **order** is the spec's list order and nothing else. Java must never
   hardcode it. This is the single highest-risk defect in the project (PRD 5.6):
   a silent column reorder produces a model that runs fine and scores garbage.
3. There are **no NaNs** in the output matrix. Every op has an explicit fill.
   XGBoost's native missing-value handling is better modelling, but it exports to
   ONNX as ``missing_tracks_true`` branch metadata, which is a parity landmine
   across runtimes. Explicit fills trade a little model quality for a guarantee
   that Python and Java walk identical tree paths.

All fitted state (frequency tables, domain families) is derived from the TRAIN
split only. Unseen categories map to a dedicated bucket, never dropped.
"""

from __future__ import annotations

import math
from typing import Any

import numpy as np
import pandas as pd

# --- Operation set -----------------------------------------------------------
# Kept deliberately small. Every op added here is an op that must be implemented
# and parity-tested in Java, so the bar for adding one is "no existing op works".

OP_RAW = "RAW"                        # numeric passthrough
OP_LOG1P = "LOG1P"                    # log1p(x)
OP_CENTS_FRACTION = "CENTS_FRACTION"  # x - floor(x); the cents part of an amount
OP_FREQ = "FREQ"                      # train-frequency of the category
OP_ONE_HOT = "ONE_HOT"                # 1.0 if the value equals a fixed category
OP_IS_PRESENT = "IS_PRESENT"          # 1.0 if the source is non-null
OP_NULL_COUNT = "NULL_COUNT"          # count of nulls across a named column set
OP_TIME_SIN = "TIME_SIN"              # cyclical encoding of a time-derived bucket
OP_TIME_COS = "TIME_COS"
OP_EMAIL_FAMILY = "EMAIL_FAMILY"      # domain -> provider-family code
OP_EMAIL_MATCH = "EMAIL_MATCH"        # 1.0 if payer and recipient families agree

NULL_KEY = "__NULL__"
UNSEEN_KEY = "__UNSEEN__"

# Sentinel used for every numeric fill. Chosen negative because all genuine
# values in the numeric columns below are >= 0, so the model can separate
# "missing" from "small" without a NaN ever entering the tensor.
MISSING_FILL = -1.0

# --- Source columns ----------------------------------------------------------

COUNT_COLS = [f"C{i}" for i in range(1, 15)]
DELTA_COLS = ["D1", "D2", "D3", "D4", "D10", "D15"]
FREQ_NUMERIC_COLS = ["card1", "card2", "card3", "card5", "addr1", "addr2"]
FREQ_STRING_COLS = ["card4", "card6", "DeviceType"]
PRODUCT_CODES = ["w", "c", "r", "h", "s"]  # lowercased; see canonical_key

# Columns whose null-ness is counted into the `null_count` feature. This list is
# stored in the spec so Java counts exactly the same set.
NULL_COUNT_COLS = (
    ["TransactionAmt", "ProductCD", "P_emaildomain", "R_emaildomain",
     "DeviceType", "DeviceInfo"]
    + FREQ_NUMERIC_COLS
    + ["card4", "card6"]
    + COUNT_COLS
    + DELTA_COLS
)

# Provider families for email domains. Grouping matters more than the specific
# buckets: raw domains have a long tail that frequency-encodes into noise.
_EMAIL_FAMILY_RULES: dict[str, tuple[str, ...]] = {
    "gmail": ("gmail.com", "gmail"),
    "yahoo": ("yahoo.com", "yahoo.com.mx", "yahoo.co.uk", "yahoo.co.jp",
              "yahoo.de", "yahoo.fr", "yahoo.es", "ymail.com", "rocketmail.com",
              "frontiernet.net"),
    "microsoft": ("hotmail.com", "outlook.com", "live.com", "msn.com",
                  "hotmail.co.uk", "hotmail.fr", "hotmail.es", "hotmail.de",
                  "live.com.mx", "live.fr", "outlook.es"),
    "apple": ("icloud.com", "me.com", "mac.com"),
    "anonymous": ("anonymous.com",),
    "comcast": ("comcast.net",),
    "aol": ("aol.com", "aim.com"),
}
EMAIL_FAMILIES = ["gmail", "yahoo", "microsoft", "apple", "anonymous",
                  "comcast", "aol", "other", NULL_KEY]


def _email_family_codes() -> dict[str, float]:
    return {name: float(i) for i, name in enumerate(EMAIL_FAMILIES)}


def _build_email_domain_map() -> dict[str, float]:
    """Flatten the family rules into a plain domain -> family-code lookup.

    Java performs a single map lookup with no rule evaluation, so the rules never
    have to be ported.
    """
    codes = _email_family_codes()
    out: dict[str, float] = {}
    for family, domains in _EMAIL_FAMILY_RULES.items():
        for domain in domains:
            out[domain] = codes[family]
    return out


# --- Canonical key formatting -------------------------------------------------

def canonical_key(value: Any) -> str:
    """Render a raw source value as the string used to key frequency tables.

    Java implements exactly this and the parity test proves it. The rules:
      * null / NaN                -> ``__NULL__``
      * numeric with no fraction  -> integer form, so 1234.0 and 1234 agree
      * numeric with a fraction   -> ``repr`` of the double
      * anything else             -> trimmed, lowercased string

    The integral case is the one that matters in practice: pandas reads `card1`
    as float64 because the column contains NaN, so a naive ``str()`` would
    produce "1234.0" at training time and "1234" at serving time, silently
    sending every lookup to the UNSEEN bucket.
    """
    if value is None:
        return NULL_KEY
    if isinstance(value, float) and math.isnan(value):
        return NULL_KEY
    if isinstance(value, (bool, np.bool_)):
        return str(bool(value)).lower()
    if isinstance(value, (int, np.integer)):
        return str(int(value))
    if isinstance(value, (float, np.floating)):
        v = float(value)
        return str(int(v)) if v.is_integer() else repr(v)
    return str(value).strip().lower()


def _canonical_numeric_series(col: pd.Series) -> pd.Series:
    """Vectorised ``canonical_key`` for a numeric source column."""
    s = pd.to_numeric(col, errors="coerce")
    out = pd.Series(NULL_KEY, index=col.index, dtype=object)
    present = s.notna()
    integral = present & (s == np.floor(s))
    out.loc[integral] = s.loc[integral].astype("int64").astype(str)
    fractional = present & ~integral
    if fractional.any():
        out.loc[fractional] = s.loc[fractional].map(lambda v: repr(float(v)))
    return out


def _canonical_string_series(col: pd.Series) -> pd.Series:
    """Vectorised ``canonical_key`` for a string source column."""
    out = col.astype("object").where(col.notna(), None)
    return out.map(canonical_key)


def canonical_series(df: pd.DataFrame, column: str, source_type: str) -> pd.Series:
    if column not in df.columns:
        return pd.Series(NULL_KEY, index=df.index, dtype=object)
    if source_type == "numeric":
        return _canonical_numeric_series(df[column])
    return _canonical_string_series(df[column])


# --- Fit ----------------------------------------------------------------------

def _fit_frequency(df: pd.DataFrame, column: str, source_type: str) -> dict[str, float]:
    """Relative frequency of each category, computed on the train split only.

    Normalised rather than raw counts so the values stay scale-stable if the
    train split size changes.
    """
    keys = canonical_series(df, column, source_type)
    counts = keys.value_counts(normalize=True)
    return {str(k): float(v) for k, v in counts.items()}


def _feature(name: str, op: str, **kwargs: Any) -> dict[str, Any]:
    entry: dict[str, Any] = {"name": name, "op": op, "dtype": "float32"}
    entry.update(kwargs)
    return entry


def fit(train: pd.DataFrame) -> dict[str, Any]:
    """Fit all encoders on the train split and emit the ordered feature spec.

    Returns the dict that becomes ``feature_spec.json``. The ``features`` list
    order IS the tensor column order.
    """
    encoders: dict[str, dict[str, float]] = {}
    features: list[dict[str, Any]] = []

    # --- Amount ---
    features += [
        _feature("amt_raw", OP_RAW, source="TransactionAmt", fill=MISSING_FILL),
        _feature("amt_log1p", OP_LOG1P, source="TransactionAmt", fill=MISSING_FILL),
        # The cents fraction is a known fraud signal: automated card-testing
        # traffic clusters on round amounts, and some currency-converted
        # transactions carry a characteristic long fraction.
        _feature("amt_cents", OP_CENTS_FRACTION, source="TransactionAmt",
                 fill=MISSING_FILL),
    ]

    # --- Time. TransactionDT is a seconds offset from an unspecified epoch,
    # which is enough for hour-of-day and day-of-week structure even though the
    # absolute wall-clock time is unknown. Sin/cos so 23:00 and 00:00 are near.
    for label, divisor, period in (("hour", 3600, 24), ("dow", 86400, 7)):
        features += [
            _feature(f"{label}_sin", OP_TIME_SIN, source="TransactionDT",
                     divisor=divisor, period=period, fill=0.0),
            _feature(f"{label}_cos", OP_TIME_COS, source="TransactionDT",
                     divisor=divisor, period=period, fill=0.0),
        ]

    # --- ProductCD one-hot. Only five values, and they behave very differently.
    for code in PRODUCT_CODES:
        features.append(
            _feature(f"productcd_{code}", OP_ONE_HOT, source="ProductCD",
                     source_type="string", category=code, fill=0.0)
        )

    # --- Frequency-encoded categoricals ---
    for col in FREQ_NUMERIC_COLS:
        encoders[f"{col}_freq"] = _fit_frequency(train, col, "numeric")
        features.append(
            _feature(f"{col}_freq", OP_FREQ, source=col, source_type="numeric",
                     encoder=f"{col}_freq", fill=0.0)
        )
    for col in FREQ_STRING_COLS:
        encoders[f"{col}_freq"] = _fit_frequency(train, col, "string")
        features.append(
            _feature(f"{col}_freq", OP_FREQ, source=col, source_type="string",
                     encoder=f"{col}_freq", fill=0.0)
        )

    # --- Email domains ---
    encoders["email_family"] = _build_email_domain_map()
    other_code = _email_family_codes()["other"]
    null_code = _email_family_codes()[NULL_KEY]
    features += [
        _feature("p_email_family", OP_EMAIL_FAMILY, source="P_emaildomain",
                 source_type="string", encoder="email_family",
                 unseen=other_code, fill=null_code),
        _feature("r_email_family", OP_EMAIL_FAMILY, source="R_emaildomain",
                 source_type="string", encoder="email_family",
                 unseen=other_code, fill=null_code),
        # A payer/recipient domain mismatch is a classic account-takeover signal.
        _feature("email_match", OP_EMAIL_MATCH, sources=["P_emaildomain",
                                                         "R_emaildomain"],
                 source_type="string", encoder="email_family",
                 unseen=other_code, fill=MISSING_FILL),
    ]

    # --- Raw numeric blocks. C* are counting features, D* are already day-deltas.
    for col in COUNT_COLS + DELTA_COLS:
        features.append(_feature(col.lower(), OP_RAW, source=col, fill=MISSING_FILL))

    # --- Missingness. Identity data joins onto only ~24% of transactions, so
    # "how much do we know about this transaction" is itself signal.
    features += [
        _feature("null_count", OP_NULL_COUNT, sources=list(NULL_COUNT_COLS), fill=0.0),
        _feature("has_device_type", OP_IS_PRESENT, source="DeviceType", fill=0.0),
        _feature("has_device_info", OP_IS_PRESENT, source="DeviceInfo", fill=0.0),
    ]

    spec: dict[str, Any] = {
        "specVersion": 1,
        "nFeatures": len(features),
        "missingFill": MISSING_FILL,
        "nullKey": NULL_KEY,
        "unseenKey": UNSEEN_KEY,
        "features": features,
        "encoders": encoders,
    }
    return spec


# --- Transform ----------------------------------------------------------------

def _column(df: pd.DataFrame, name: str) -> pd.Series:
    if name in df.columns:
        return df[name]
    return pd.Series(np.nan, index=df.index, dtype="float64")


def _numeric(df: pd.DataFrame, name: str) -> pd.Series:
    return pd.to_numeric(_column(df, name), errors="coerce")


def _apply(df: pd.DataFrame, f: dict[str, Any], spec: dict[str, Any]) -> np.ndarray:
    op = f["op"]
    fill = float(f.get("fill", MISSING_FILL))

    if op == OP_RAW:
        return _numeric(df, f["source"]).fillna(fill).to_numpy(dtype=np.float64)

    if op == OP_LOG1P:
        s = _numeric(df, f["source"])
        # log1p is undefined at x <= -1; the amount column is non-negative, but
        # guard so a malformed row degrades to the fill rather than to NaN.
        out = np.where(s.notna() & (s > -1.0), np.log1p(s.fillna(0.0)), fill)
        return out.astype(np.float64)

    if op == OP_CENTS_FRACTION:
        s = _numeric(df, f["source"])
        out = np.where(s.notna(), s.fillna(0.0) - np.floor(s.fillna(0.0)), fill)
        return out.astype(np.float64)

    if op in (OP_TIME_SIN, OP_TIME_COS):
        s = _numeric(df, f["source"])
        divisor = float(f["divisor"])
        period = float(f["period"])
        bucket = np.floor(s.fillna(0.0) / divisor) % period
        angle = 2.0 * np.pi * bucket / period
        vals = np.sin(angle) if op == OP_TIME_SIN else np.cos(angle)
        return np.where(s.notna(), vals, fill).astype(np.float64)

    if op == OP_ONE_HOT:
        keys = canonical_series(df, f["source"], f.get("source_type", "string"))
        return (keys == f["category"]).to_numpy(dtype=np.float64)

    if op == OP_FREQ:
        keys = canonical_series(df, f["source"], f.get("source_type", "string"))
        table = spec["encoders"][f["encoder"]]
        mapped = keys.map(table)
        # Unseen categories fall to `fill` rather than being dropped, so a
        # category that first appears in the test split still scores.
        return mapped.fillna(fill).to_numpy(dtype=np.float64)

    if op == OP_EMAIL_FAMILY:
        keys = canonical_series(df, f["source"], "string")
        table = spec["encoders"][f["encoder"]]
        mapped = keys.map(table)
        unseen = float(f["unseen"])
        out = mapped.fillna(unseen).to_numpy(dtype=np.float64)
        return np.where(keys.to_numpy() == NULL_KEY, fill, out)

    if op == OP_EMAIL_MATCH:
        left_col, right_col = f["sources"]
        table = spec["encoders"][f["encoder"]]
        unseen = float(f["unseen"])
        left_keys = canonical_series(df, left_col, "string")
        right_keys = canonical_series(df, right_col, "string")
        left = left_keys.map(table).fillna(unseen).to_numpy(dtype=np.float64)
        right = right_keys.map(table).fillna(unseen).to_numpy(dtype=np.float64)
        known = (left_keys.to_numpy() != NULL_KEY) & (right_keys.to_numpy() != NULL_KEY)
        return np.where(known, (left == right).astype(np.float64), fill)

    if op == OP_IS_PRESENT:
        return _column(df, f["source"]).notna().to_numpy(dtype=np.float64)

    if op == OP_NULL_COUNT:
        total = np.zeros(len(df), dtype=np.float64)
        for col in f["sources"]:
            total += _column(df, col).isna().to_numpy(dtype=np.float64)
        return total

    raise ValueError(f"Unknown feature op: {op!r}")


def transform(df: pd.DataFrame, spec: dict[str, Any]) -> np.ndarray:
    """Apply the fitted spec, returning a dense ``float32[n_rows, n_features]``.

    Column order is the spec's ``features`` order, which is the contract the Java
    assembler and the ONNX model both depend on.
    """
    features = spec["features"]
    out = np.empty((len(df), len(features)), dtype=np.float32)
    for j, f in enumerate(features):
        out[:, j] = _apply(df, f, spec).astype(np.float32)

    if not np.isfinite(out).all():
        bad = [features[j]["name"]
               for j in range(out.shape[1]) if not np.isfinite(out[:, j]).all()]
        raise ValueError(
            f"Non-finite values produced by features {bad}. Every op must have an "
            "explicit fill; a NaN here would diverge between Python and ONNX."
        )
    return out


def feature_names(spec: dict[str, Any]) -> list[str]:
    return [f["name"] for f in spec["features"]]
