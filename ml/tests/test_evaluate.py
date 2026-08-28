"""Tests for the evaluation metrics.

Metrics code is where silent wrongness is most expensive: a broken metric does
not crash, it just reports a number that everyone then believes. Each test here
uses a hand-constructed case whose answer can be worked out on paper.
"""

from __future__ import annotations

import numpy as np
import pytest

from tip_ml import evaluate


class TestRecallAtPrecision:
    def test_perfect_separation_gives_full_recall(self):
        y = np.array([0, 0, 0, 0, 1, 1, 1, 1])
        s = np.array([0.1, 0.2, 0.3, 0.4, 0.6, 0.7, 0.8, 0.9])
        got = evaluate.recall_at_precision(y, s, 0.90)
        assert got["recall"] == pytest.approx(1.0)
        assert got["precision"] >= 0.90

    def test_returns_zero_when_precision_floor_unreachable(self):
        """A model that never achieves the floor must report recall 0 and a NaN
        threshold, not silently return the best available point below it."""
        # The lone positive scores LOWEST, so no threshold can isolate it: any
        # cut that catches it also catches all 99 negatives. (An earlier version
        # of this test put the positive at the top, where precision 1.0 is
        # trivially reachable -- which tested nothing.)
        y = np.array([1] + [0] * 99)
        s = np.linspace(0.0, 1.0, 100)
        got = evaluate.recall_at_precision(y, s, 0.99)
        assert got["recall"] == 0.0
        assert np.isnan(got["threshold"])

    def test_reported_point_actually_meets_the_floor(self):
        """The regression this guards: masking with `recall * ok` rather than
        excluding disqualified points can return an index where `ok` is False,
        reporting a recall at a precision below the one that was asked for."""
        rng = np.random.default_rng(3)
        y = (rng.random(2000) < 0.05).astype(int)
        s = np.clip(0.05 + 0.4 * y * rng.random(2000) + 0.1 * rng.normal(size=2000), 0, 1)
        for target in (0.20, 0.50, 0.80):
            got = evaluate.recall_at_precision(y, s, target)
            if got["recall"] > 0:
                assert got["precision"] >= target - 1e-9, target

    def test_recall_is_monotonic_in_the_precision_floor(self):
        """Demanding more precision can never buy more recall."""
        rng = np.random.default_rng(7)
        y = (rng.random(3000) < 0.05).astype(int)
        s = np.clip(0.05 + 0.5 * y * rng.random(3000) + 0.1 * rng.normal(size=3000), 0, 1)
        recalls = [evaluate.recall_at_precision(y, s, t)["recall"]
                   for t in (0.10, 0.30, 0.50, 0.70)]
        assert recalls == sorted(recalls, reverse=True)


class TestPrecisionAtK:
    def test_all_top_k_positive(self):
        y = np.array([1, 1, 1, 0, 0, 0])
        s = np.array([0.9, 0.8, 0.7, 0.3, 0.2, 0.1])
        assert evaluate.precision_at_k(y, s, 3) == pytest.approx(1.0)

    def test_none_of_top_k_positive(self):
        y = np.array([0, 0, 0, 1, 1, 1])
        s = np.array([0.9, 0.8, 0.7, 0.3, 0.2, 0.1])
        assert evaluate.precision_at_k(y, s, 3) == pytest.approx(0.0)

    def test_k_larger_than_dataset_is_clamped(self):
        """Asking for precision@1000 on 10 rows must not raise; it is simply the
        precision over everything, which is the base rate."""
        y = np.array([1, 0, 0, 0, 0])
        s = np.array([0.9, 0.4, 0.3, 0.2, 0.1])
        assert evaluate.precision_at_k(y, s, 1000) == pytest.approx(0.2)


class TestPrecisionRecallAtThreshold:
    def test_hand_computed_confusion_matrix(self):
        y = np.array([1, 1, 0, 0, 1, 0])
        s = np.array([0.9, 0.8, 0.7, 0.2, 0.1, 0.05])
        # At 0.5: flagged = {0.9(TP), 0.8(TP), 0.7(FP)}; missed positive = 0.1(FN)
        got = evaluate.precision_recall_at_threshold(y, s, 0.5)
        assert (got["tp"], got["fp"], got["fn"]) == (2, 1, 1)
        assert got["precision"] == pytest.approx(2 / 3)
        assert got["recall"] == pytest.approx(2 / 3)
        assert got["flagged"] == 3

    def test_threshold_zero_flags_everything(self):
        y = np.array([1, 0, 0, 0])
        s = np.array([0.4, 0.3, 0.2, 0.1])
        got = evaluate.precision_recall_at_threshold(y, s, 0.0)
        assert got["flagged_rate"] == pytest.approx(1.0)
        assert got["recall"] == pytest.approx(1.0)
        assert got["fn"] == 0

    def test_no_division_by_zero_when_nothing_is_flagged(self):
        y = np.array([1, 0, 0])
        s = np.array([0.1, 0.05, 0.01])
        got = evaluate.precision_recall_at_threshold(y, s, 0.99)
        assert got["precision"] == 0.0
        assert got["f1"] == 0.0


class TestCalibration:
    def test_perfectly_calibrated_scores_match_observed_rate(self):
        rng = np.random.default_rng(11)
        s = rng.random(40_000)
        y = (rng.random(40_000) < s).astype(int)   # by construction P(y=1) = s
        for b in evaluate.calibration_bins(y, s, n_bins=10):
            if b["count"] > 200:
                assert abs(b["mean_predicted"] - b["observed_rate"]) < 0.05

    def test_bins_partition_every_row(self):
        rng = np.random.default_rng(5)
        s = rng.random(1000)
        y = (rng.random(1000) < 0.3).astype(int)
        assert sum(b["count"] for b in evaluate.calibration_bins(y, s, 10)) == 1000

    def test_score_of_exactly_one_is_not_dropped(self):
        """The last bin is closed on the right; a score of exactly 1.0 belongs
        somewhere, and dropping it would silently lose rows from the curve."""
        y = np.array([1, 0, 1])
        s = np.array([1.0, 0.0, 0.5])
        assert sum(b["count"] for b in evaluate.calibration_bins(y, s, 10)) == 3


class TestEvaluateContract:
    @pytest.fixture
    def result(self):
        rng = np.random.default_rng(13)
        y = (rng.random(5000) < 0.035).astype(int)
        s = np.clip(0.03 + 0.5 * y * rng.random(5000) + 0.08 * rng.normal(size=5000), 0, 1)
        return evaluate.evaluate(y, s, threshold=0.3, label="unit-test")

    def test_accuracy_is_never_reported(self, result):
        """At a 3.5% base rate, 'never fraud' scores 96.5%. That number is not
        computed anywhere, and this test is what keeps it that way."""
        assert "accuracy" not in result
        blob = repr(result).lower()
        assert "accuracy" not in blob

    def test_roc_auc_key_is_named_to_signal_its_status(self, result):
        """The key is `roc_auc_demoted`, not `roc_auc`. Naming carries the caveat
        into anything that reads the dict, including the model card generator."""
        assert "roc_auc_demoted" in result
        assert "roc_auc" not in result

    def test_headline_metrics_present(self, result):
        for key in ("pr_auc", "brier", "recall_at_precision",
                    "precision_at_k", "calibration", "base_rate"):
            assert key in result, key

    def test_every_value_is_json_serialisable(self, result):
        """metrics.json must be writable; a stray numpy scalar breaks json.dumps
        and would fail the pipeline after training has already been paid for."""
        import json
        json.dumps(result)

    def test_pr_auc_of_a_random_model_approximates_the_base_rate(self):
        """The property that makes PR-AUC interpretable: random guessing scores
        the base rate, not 0.5. This is why 0.46 at a 3.4% base rate is a 13x
        lift while ROC-AUC 0.89 is only 1.8x over its own random baseline."""
        rng = np.random.default_rng(17)
        y = (rng.random(20_000) < 0.05).astype(int)
        s = rng.random(20_000)
        got = evaluate.evaluate(y, s, label="random")
        assert abs(got["pr_auc"] - got["base_rate"]) < 0.01
        assert abs(got["roc_auc_demoted"] - 0.5) < 0.02

    def test_perfect_model_scores_one(self):
        y = np.array([0] * 90 + [1] * 10)
        s = np.array([0.1] * 90 + [0.9] * 10)
        got = evaluate.evaluate(y, s, label="perfect")
        assert got["pr_auc"] == pytest.approx(1.0)
        assert got["roc_auc_demoted"] == pytest.approx(1.0)
