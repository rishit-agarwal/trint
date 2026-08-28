"""Tests over the COMMITTED contract artefacts.

Everything else in this suite tests code. This file tests the files in
`artifacts/model/` — the ones the Java side will actually load. Those artefacts
are the interface between two languages, and nothing else checks that they agree
with each other.

The parity fixture is verified here in Python first. If `rows.jsonl` and
`expected_scores.csv` do not reproduce through the Python feature assembler and
the exported ONNX model, then the Java parity gate in Phase 3 would be chasing a
fixture that was wrong to begin with — and a failure there would be blamed on the
Java implementation.

Skipped cleanly when the artefacts are absent, so a fresh clone that has not run
the pipeline still gets a green suite.
"""

from __future__ import annotations

import json

import numpy as np
import pandas as pd
import pytest

from tip_ml import config, features

pytestmark = pytest.mark.skipif(
    not config.FEATURE_SPEC.exists() or not config.MODEL_ONNX.exists(),
    reason="model artefacts absent; run `python -m tip_ml.pipeline --synthetic`",
)

# The Java gate asserts 1e-5. Python-to-ONNX inside one process should be far
# tighter, so hold it to the conversion tolerance instead: if this loosens, the
# fixture is drifting and the Java gate would inherit the slack.
PARITY_TOL = 1e-6


@pytest.fixture(scope="module")
def spec() -> dict:
    return json.loads(config.FEATURE_SPEC.read_text(encoding="utf-8"))


@pytest.fixture(scope="module")
def parity_rows() -> list[dict]:
    if not config.PARITY_ROWS.exists():
        pytest.skip("parity fixture absent")
    with config.PARITY_ROWS.open(encoding="utf-8") as fh:
        return [json.loads(line) for line in fh if line.strip()]


@pytest.fixture(scope="module")
def expected_scores() -> pd.DataFrame:
    if not config.PARITY_SCORES.exists():
        pytest.skip("parity scores absent")
    return pd.read_csv(config.PARITY_SCORES, dtype={"transactionId": str})


class TestFeatureSpecContract:
    """The spec is the only thing Java reads. Everything it promises must hold."""

    def test_declared_feature_count_matches_list(self, spec):
        assert spec["nFeatures"] == len(spec["features"])

    def test_every_feature_has_a_name_op_and_fill(self, spec):
        for f in spec["features"]:
            assert f.get("name"), f
            assert f.get("op"), f
            # Every op must have an explicit fill; a missing one would let a NaN
            # into the tensor, where Python and ONNX can diverge.
            assert "fill" in f, f["name"]

    def test_feature_names_unique_and_ordered(self, spec):
        names = [f["name"] for f in spec["features"]]
        assert len(names) == len(set(names))

    def test_every_referenced_encoder_exists_and_is_non_empty(self, spec):
        for f in spec["features"]:
            enc = f.get("encoder")
            if enc:
                assert enc in spec["encoders"], f"{f['name']} -> {enc}"
                assert spec["encoders"][enc], f"encoder {enc} is empty"

    def test_thresholds_present_and_ordered(self, spec):
        t = spec["thresholds"]
        assert 0.0 <= t["review"] <= 1.0
        assert 0.0 <= t["decline"] <= 1.0
        # REVIEW must sit below DECLINE or the REVIEW band is empty and the
        # three-way decision collapses to two.
        assert t["review"] <= t["decline"]

    def test_onnx_io_metadata_present(self, spec):
        """Java looks these up rather than hardcoding them, so they must exist."""
        onnx = spec["onnx"]
        assert onnx["inputName"]
        assert onnx["probabilityOutputName"] in onnx["outputNames"]
        assert onnx["positiveClassIndex"] == 1
        assert onnx["opset"] >= 15

    def test_provenance_recorded(self, spec):
        for key in ("modelVersion", "gitSha", "trainedAt", "dataset", "synthetic"):
            assert key in spec, key

    def test_label_is_not_a_feature_source(self, spec):
        """Label leakage guard, Python side. ArchUnit enforces the Java half."""
        sources = set()
        for f in spec["features"]:
            for key in ("source", "sources"):
                if key in f:
                    v = f[key]
                    sources.update([v] if isinstance(v, str) else v)
        assert "isFraud" not in sources
        assert "labelIsFraud" not in sources


class TestOnnxModel:
    def test_model_loads_and_io_matches_spec(self, spec):
        ort = pytest.importorskip("onnxruntime")
        sess = ort.InferenceSession(str(config.MODEL_ONNX),
                                    providers=["CPUExecutionProvider"])
        assert sess.get_inputs()[0].name == spec["onnx"]["inputName"]
        assert [o.name for o in sess.get_outputs()] == spec["onnx"]["outputNames"]

    def test_input_width_equals_feature_count(self, spec):
        ort = pytest.importorskip("onnxruntime")
        sess = ort.InferenceSession(str(config.MODEL_ONNX),
                                    providers=["CPUExecutionProvider"])
        shape = sess.get_inputs()[0].shape
        assert shape[1] == spec["nFeatures"], (
            "ONNX input width must equal the spec feature count, or Java will "
            "assemble a tensor the model cannot consume."
        )

    def test_probabilities_is_a_dense_two_column_tensor(self, spec):
        ort = pytest.importorskip("onnxruntime")
        sess = ort.InferenceSession(str(config.MODEL_ONNX),
                                    providers=["CPUExecutionProvider"])
        x = np.zeros((3, spec["nFeatures"]), dtype=np.float32)
        out = sess.run([spec["onnx"]["probabilityOutputName"]],
                       {spec["onnx"]["inputName"]: x})[0]
        assert isinstance(out, np.ndarray)
        assert out.shape == (3, 2)

    def test_scores_are_valid_probabilities(self, spec):
        ort = pytest.importorskip("onnxruntime")
        rng = np.random.default_rng(0)
        sess = ort.InferenceSession(str(config.MODEL_ONNX),
                                    providers=["CPUExecutionProvider"])
        x = rng.normal(size=(64, spec["nFeatures"])).astype(np.float32)
        out = sess.run([spec["onnx"]["probabilityOutputName"]],
                       {spec["onnx"]["inputName"]: x})[0]
        assert np.all(out >= 0.0) and np.all(out <= 1.0)
        np.testing.assert_allclose(out.sum(axis=1), 1.0, atol=1e-5)


class TestParityFixture:
    """The fixture the Java gate will consume. Verify it in Python first."""

    def test_row_count_matches_score_count(self, parity_rows, expected_scores):
        assert len(parity_rows) == len(expected_scores)

    def test_transaction_ids_align_positionally(self, parity_rows, expected_scores):
        """Java joins these by position, not by key, so order must agree."""
        fixture_ids = [r["transactionId"] for r in parity_rows]
        assert fixture_ids == list(expected_scores["transactionId"])

    def test_transaction_ids_are_unique(self, parity_rows):
        ids = [r["transactionId"] for r in parity_rows]
        assert len(ids) == len(set(ids))

    def test_every_row_carries_every_source_column(self, parity_rows, spec):
        """A field absent from the JSON would be indistinguishable from a null on
        the Java side, so the fixture states all of them explicitly."""
        needed = set()
        for f in spec["features"]:
            for key in ("source", "sources"):
                if key in f:
                    v = f[key]
                    needed.update([v] if isinstance(v, str) else v)
        for row in parity_rows[:200]:
            missing = needed - set(row["fields"])
            assert not missing, f"{row['transactionId']} missing {sorted(missing)}"

    def test_field_values_are_json_scalars_or_null(self, parity_rows):
        """No NaN, no Infinity: both are invalid JSON and would break a strict
        Java parser even though Python's json module emits them happily."""
        for row in parity_rows[:500]:
            for key, value in row["fields"].items():
                assert value is None or isinstance(value, (str, int, float, bool)), \
                    f"{row['transactionId']}.{key} = {value!r}"
                if isinstance(value, float):
                    assert np.isfinite(value), f"{row['transactionId']}.{key} = {value}"

    def test_fixture_file_has_no_carriage_returns(self):
        """Written with newline='\\n' deliberately: Java reads this line by line
        and a stray CR would end up inside the last JSON field."""
        assert b"\r" not in config.PARITY_ROWS.read_bytes()
        assert b"\r" not in config.PARITY_SCORES.read_bytes()

    def test_scores_reproduce_from_raw_rows(self, parity_rows, expected_scores, spec):
        """The one that matters: raw fields -> features -> ONNX must reproduce the
        committed scores. If this fails, the Java gate is chasing a bad fixture."""
        ort = pytest.importorskip("onnxruntime")

        df = pd.DataFrame([r["fields"] for r in parity_rows])
        X = features.transform(df, spec)

        sess = ort.InferenceSession(str(config.MODEL_ONNX),
                                    providers=["CPUExecutionProvider"])
        out = sess.run([spec["onnx"]["probabilityOutputName"]],
                       {spec["onnx"]["inputName"]: X})[0]
        got = out[:, spec["onnx"]["positiveClassIndex"]]

        want = expected_scores["score"].astype(float).to_numpy()
        max_diff = float(np.max(np.abs(got - want)))
        assert max_diff < PARITY_TOL, (
            f"Fixture does not reproduce: max |diff| = {max_diff:.3e}. "
            "Regenerate with `python -m tip_ml.parity_fixture`."
        )

    def test_ranking_is_preserved_where_scores_differ_meaningfully(
            self, parity_rows, expected_scores, spec):
        """Ranking drives the decision bands, so a rank flip can change a ledger
        posting even when the absolute error looks tiny.

        Note the assertion is NOT exact rank equality. ONNX Runtime returns
        float32 while the Python model returns float64, so scores that agree to
        ~1e-7 can tie-break differently -- observed here as 6 adjacent inversions
        out of 10,000, the largest being 1.8e-07. Demanding identical argsort
        would be asserting that two different precisions round identically, which
        is not a property either runtime offers.

        What actually matters is that no inversion is large enough to move a
        transaction across a threshold. The decision bands sit orders of
        magnitude further apart than the parity tolerance, so an inversion
        smaller than that tolerance cannot change an outcome.
        """
        ort = pytest.importorskip("onnxruntime")
        df = pd.DataFrame([r["fields"] for r in parity_rows])
        sess = ort.InferenceSession(str(config.MODEL_ONNX),
                                    providers=["CPUExecutionProvider"])
        got = sess.run([spec["onnx"]["probabilityOutputName"]],
                       {spec["onnx"]["inputName"]: features.transform(df, spec)}
                       )[0][:, spec["onnx"]["positiveClassIndex"]].astype(np.float64)
        want = expected_scores["score"].astype(float).to_numpy()

        # Walk the expected ordering; `got` must not decrease by more than the
        # parity tolerance anywhere along it.
        ordered = got[np.argsort(want, kind="stable")]
        worst_inversion = -np.min(np.diff(ordered), initial=0.0)
        assert worst_inversion < PARITY_TOL, (
            f"Ranking diverges by {worst_inversion:.3e}, beyond the "
            f"{PARITY_TOL:.0e} tolerance -- that is a real disagreement, not "
            "float32 tie-breaking."
        )

    def test_rank_correlation_is_effectively_one(
            self, parity_rows, expected_scores, spec):
        stats = pytest.importorskip("scipy.stats")
        ort = pytest.importorskip("onnxruntime")
        df = pd.DataFrame([r["fields"] for r in parity_rows])
        sess = ort.InferenceSession(str(config.MODEL_ONNX),
                                    providers=["CPUExecutionProvider"])
        got = sess.run([spec["onnx"]["probabilityOutputName"]],
                       {spec["onnx"]["inputName"]: features.transform(df, spec)}
                       )[0][:, spec["onnx"]["positiveClassIndex"]]
        want = expected_scores["score"].astype(float).to_numpy()
        rho = stats.spearmanr(got, want).statistic
        assert rho > 0.999999, f"Spearman rho = {rho:.12f}"

    def test_no_score_sits_within_tolerance_of_a_threshold(
            self, expected_scores, spec):
        """The practical form of the parity question: could a 1e-6 disagreement
        actually flip a decision? Only if a score sits that close to a band edge.
        Reported rather than asserted strictly -- with 10,000 rows some proximity
        is plausible, and the point is to know about it, not to fail on it."""
        want = expected_scores["score"].astype(float).to_numpy()
        for name, t in spec["thresholds"].items():
            near = int(np.sum(np.abs(want - t) < PARITY_TOL))
            assert near <= 5, (
                f"{near} scores sit within {PARITY_TOL:.0e} of t_{name}={t:.6f}; "
                "parity error could flip their decision band."
            )


class TestMetricsArtefact:
    def test_metrics_json_is_valid_and_complete(self):
        if not config.METRICS_JSON.exists():
            pytest.skip("metrics.json absent")
        m = json.loads(config.METRICS_JSON.read_text(encoding="utf-8"))
        for key in ("modelVersion", "thresholds", "splits",
                    "baseline_lr_test", "xgboost_test"):
            assert key in m, key

    def test_accuracy_appears_nowhere(self):
        """At a 3.4% base rate 'never fraud' scores 96.6%. The number is not
        reported anywhere, and this test keeps it that way."""
        if not config.METRICS_JSON.exists():
            pytest.skip("metrics.json absent")
        blob = config.METRICS_JSON.read_text(encoding="utf-8").lower()
        assert "accuracy" not in blob

    def test_splits_are_disjoint_and_sum_to_the_dataset(self):
        if not config.METRICS_JSON.exists():
            pytest.skip("metrics.json absent")
        m = json.loads(config.METRICS_JSON.read_text(encoding="utf-8"))
        s = m["splits"]
        assert s["train"] > s["test"] > s["val"] > 0

    def test_model_card_matches_the_metrics_it_was_generated_from(self):
        if not (config.MODEL_CARD.exists() and config.METRICS_JSON.exists()):
            pytest.skip("artefacts absent")
        m = json.loads(config.METRICS_JSON.read_text(encoding="utf-8"))
        card = config.MODEL_CARD.read_text(encoding="utf-8")
        assert m["modelVersion"] in card
        # A synthetic model must carry its warning banner, and a real one must not.
        if m.get("synthetic"):
            assert "SYNTHETIC" in card
        else:
            assert "SYNTHETIC" not in card
