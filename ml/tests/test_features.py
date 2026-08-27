"""Tests for the feature contract.

These guard the properties the Java assembler depends on. A failure here means
`feature_spec.json` no longer describes what `transform` actually does, which is
the failure mode that produces a model that runs fine and scores garbage.
"""

from __future__ import annotations

import json

import numpy as np
import pandas as pd
import pytest

from tip_ml import features


class TestCanonicalKey:
    def test_integral_float_formats_without_decimal_point(self):
        """The bug this exists to prevent: pandas reads `card1` as float64
        because the column contains NaN, so a naive str() yields "1234.0" at fit
        time and "1234" at serving time, sending every lookup to UNSEEN."""
        assert features.canonical_key(1234.0) == "1234"
        assert features.canonical_key(1234) == "1234"
        assert features.canonical_key(np.float64(1234.0)) == "1234"
        assert features.canonical_key(np.int64(1234)) == "1234"

    def test_missing_variants_collapse_to_one_key(self):
        assert features.canonical_key(None) == features.NULL_KEY
        assert features.canonical_key(float("nan")) == features.NULL_KEY
        assert features.canonical_key(np.nan) == features.NULL_KEY

    def test_strings_are_trimmed_and_lowercased(self):
        assert features.canonical_key("  Visa ") == "visa"
        assert features.canonical_key("GMAIL.COM") == "gmail.com"

    def test_fractional_float_keeps_precision(self):
        assert features.canonical_key(12.5) == "12.5"

    def test_vectorised_matches_scalar(self):
        col = pd.Series([1234.0, np.nan, 7.0, 12.5])
        got = list(features._canonical_numeric_series(col))
        want = [features.canonical_key(v) for v in col]
        assert got == want


class TestSpec:
    def test_spec_is_json_serialisable(self, spec):
        """It has to survive the round trip to feature_spec.json intact, since
        that file is the only thing Java reads."""
        restored = json.loads(json.dumps(spec))
        assert restored["nFeatures"] == spec["nFeatures"]
        assert [f["name"] for f in restored["features"]] == features.feature_names(spec)

    def test_feature_names_are_unique(self, spec):
        names = features.feature_names(spec)
        assert len(names) == len(set(names))

    def test_declared_count_matches_actual(self, spec):
        assert spec["nFeatures"] == len(spec["features"])

    def test_every_op_is_known(self, spec):
        known = {
            features.OP_RAW, features.OP_LOG1P, features.OP_CENTS_FRACTION,
            features.OP_FREQ, features.OP_ONE_HOT, features.OP_IS_PRESENT,
            features.OP_NULL_COUNT, features.OP_TIME_SIN, features.OP_TIME_COS,
            features.OP_EMAIL_FAMILY, features.OP_EMAIL_MATCH,
        }
        assert {f["op"] for f in spec["features"]} <= known

    def test_every_referenced_encoder_exists(self, spec):
        for f in spec["features"]:
            if "encoder" in f:
                assert f["encoder"] in spec["encoders"], f["name"]


class TestTransform:
    def test_shape_and_dtype(self, spec, test_df):
        X = features.transform(test_df, spec)
        assert X.shape == (len(test_df), spec["nFeatures"])
        assert X.dtype == np.float32

    def test_output_is_always_finite(self, spec, test_df):
        """No NaN or inf may reach the model. XGBoost's native missing handling
        exports to ONNX as branch metadata that is a parity risk across runtimes,
        so every op carries an explicit fill instead."""
        X = features.transform(test_df, spec)
        assert np.isfinite(X).all()

    def test_all_null_frame_still_produces_a_full_vector(self, spec, test_df):
        """A transaction missing every optional field must still score. The
        pipeline may never drop a transaction because its data is thin."""
        empty = test_df.copy()
        for col in empty.columns:
            if col not in ("TransactionID", "isFraud"):
                empty[col] = np.nan
        X = features.transform(empty, spec)
        assert X.shape == (len(empty), spec["nFeatures"])
        assert np.isfinite(X).all()

    def test_missing_column_entirely_is_tolerated(self, spec, test_df):
        """Serving-time records arrive as Avro maps; a field absent from the map
        must behave like a null, not raise."""
        dropped = test_df.drop(columns=["DeviceInfo", "card5", "D10"])
        X = features.transform(dropped, spec)
        assert np.isfinite(X).all()

    def test_rows_are_independent(self, spec, test_df):
        """Row-wise independence is what makes streaming inference equivalent to
        batch scoring. If any feature depended on other rows in the batch, the
        service would score differently under different batch sizes -- and the
        offline metrics would not describe the online system."""
        full = features.transform(test_df, spec)
        subset = features.transform(test_df.iloc[10:20], spec)
        np.testing.assert_array_equal(subset, full[10:20])

    def test_batch_size_does_not_change_scores(self, spec, test_df):
        one_at_a_time = np.vstack([
            features.transform(test_df.iloc[[i]], spec) for i in range(25)
        ])
        np.testing.assert_array_equal(one_at_a_time, features.transform(test_df.head(25), spec))


class TestLeakage:
    def test_encoders_derive_from_train_only(self, train_df, test_df):
        """The PRD's leakage guard: fitted state must not move when the data it
        was not fitted on changes. If truncating the test set alters an encoder,
        the encoder saw the future."""
        spec_a = features.fit(train_df)
        spec_b = features.fit(train_df)
        assert spec_a["encoders"] == spec_b["encoders"]

        # Same train, different downstream data -> identical fitted state.
        X_full = features.transform(test_df, spec_a)
        X_truncated = features.transform(test_df.head(50), spec_a)
        np.testing.assert_array_equal(X_truncated, X_full[:50])

    def test_label_column_is_never_a_feature_source(self, spec):
        """ArchUnit enforces the equivalent rule on the Java side; this is the
        Python half of the same guard."""
        sources = set()
        for f in spec["features"]:
            for key in ("source", "sources"):
                if key in f:
                    v = f[key]
                    sources.update([v] if isinstance(v, str) else v)
        assert "isFraud" not in sources
        assert "labelIsFraud" not in sources

    def test_unseen_category_falls_back_not_crashes(self, spec, test_df):
        """A category first seen in production must score, not throw. Dropping it
        would mean the pipeline loses a transaction because of a new merchant."""
        novel = test_df.copy()
        novel["card4"] = "a-scheme-that-did-not-exist-at-training-time"
        X = features.transform(novel, spec)
        idx = features.feature_names(spec).index("card4_freq")
        # Falls to the feature's fill value (0.0), meaning "never seen in train".
        assert np.allclose(X[:, idx], 0.0)


class TestOps:
    def test_cents_fraction(self, spec, test_df):
        df = test_df.copy()
        df["TransactionAmt"] = [10.00, 10.25, 99.99, 0.50] + [5.0] * (len(df) - 4)
        X = features.transform(df, spec)
        idx = features.feature_names(spec).index("amt_cents")
        np.testing.assert_allclose(X[:4, idx], [0.0, 0.25, 0.99, 0.50], atol=1e-5)

    def test_log1p(self, spec, test_df):
        df = test_df.copy()
        df["TransactionAmt"] = [0.0, 1.0, 99.0] + [5.0] * (len(df) - 3)
        X = features.transform(df, spec)
        idx = features.feature_names(spec).index("amt_log1p")
        np.testing.assert_allclose(
            X[:3, idx], np.log1p([0.0, 1.0, 99.0]).astype(np.float32), atol=1e-6)

    def test_time_cyclical_wraps(self, spec, test_df):
        """Hour 23 and hour 0 must be adjacent in the encoding, which is the
        entire point of using sin/cos rather than the raw bucket index."""
        df = test_df.copy()
        df["TransactionDT"] = [23 * 3600, 24 * 3600, 0] + [3600] * (len(df) - 3)
        X = features.transform(df, spec)
        names = features.feature_names(spec)
        sin_i, cos_i = names.index("hour_sin"), names.index("hour_cos")
        # Hour 24 wraps to hour 0.
        assert X[1, sin_i] == pytest.approx(X[2, sin_i], abs=1e-6)
        assert X[1, cos_i] == pytest.approx(X[2, cos_i], abs=1e-6)
        # And 23 is close to 0 in the encoded space.
        d_23_to_0 = np.hypot(X[0, sin_i] - X[2, sin_i], X[0, cos_i] - X[2, cos_i])
        assert d_23_to_0 < 0.6

    def test_one_hot_is_mutually_exclusive(self, spec, test_df):
        X = features.transform(test_df, spec)
        names = features.feature_names(spec)
        cols = [names.index(f"productcd_{c}") for c in features.PRODUCT_CODES]
        # Every row's ProductCD is one of the five, so exactly one flag is set.
        assert set(np.unique(X[:, cols].sum(axis=1))) <= {1.0}

    def test_email_match_flags_agreement(self, spec, test_df):
        df = test_df.copy()
        df["P_emaildomain"] = ["gmail.com", "gmail.com", None] + ["yahoo.com"] * (len(df) - 3)
        df["R_emaildomain"] = ["gmail.com", "yahoo.com", "gmail.com"] + ["yahoo.com"] * (len(df) - 3)
        X = features.transform(df, spec)
        idx = features.feature_names(spec).index("email_match")
        assert X[0, idx] == 1.0                      # same family
        assert X[1, idx] == 0.0                      # different family
        assert X[2, idx] == features.MISSING_FILL    # unknown on one side

    def test_null_count_rises_with_missingness(self, spec, test_df):
        idx = features.feature_names(spec).index("null_count")
        dense = features.transform(test_df, spec)[:, idx]
        sparse_df = test_df.copy()
        for col in features.DELTA_COLS:
            sparse_df[col] = np.nan
        sparse = features.transform(sparse_df, spec)[:, idx]
        assert (sparse >= dense).all()
        assert sparse.mean() > dense.mean()
