"""Tests for decision-threshold selection.

These thresholds drive ledger postings: a score above `t_decline` debits the
customer and credits FRAUD_RESERVE rather than the merchant. So a wrong threshold
does not merely degrade a metric, it moves money to the wrong account.
"""

from __future__ import annotations

import numpy as np
import pytest

from tip_ml import threshold


@pytest.fixture
def separable():
    """A model with real but imperfect signal, so both thresholds are findable."""
    rng = np.random.default_rng(23)
    y = (rng.random(6000) < 0.05).astype(int)
    s = np.clip(0.04 + 0.6 * y * rng.random(6000) + 0.07 * rng.normal(size=6000), 0, 1)
    return y, s


class TestExpectedCost:
    def test_cost_is_the_stated_formula(self):
        y = np.array([1, 1, 0, 0])
        s = np.array([0.9, 0.1, 0.8, 0.2])
        # At 0.5: flagged {0.9 (TP), 0.8 (FP)}; missed {0.1 (FN)} -> 1 FN, 1 FP.
        assert threshold.expected_cost(y, s, 0.5, c_fn=100, c_fp=1) == pytest.approx(101.0)

    def test_flagging_everything_costs_only_false_positives(self):
        y = np.array([1, 0, 0, 0])
        s = np.array([0.5, 0.5, 0.5, 0.5])
        assert threshold.expected_cost(y, s, 0.0, c_fn=100, c_fp=1) == pytest.approx(3.0)

    def test_flagging_nothing_costs_only_false_negatives(self):
        y = np.array([1, 1, 0, 0])
        s = np.array([0.1, 0.2, 0.3, 0.4])
        assert threshold.expected_cost(y, s, 1.1, c_fn=100, c_fp=1) == pytest.approx(200.0)

    def test_asymmetric_ratio_drives_the_threshold_down(self, separable):
        """The 100:1 ratio is why t_review is aggressive: missing fraud is
        modelled as 100x worse than a false alarm, so the optimum flags widely.
        A symmetric ratio should pick a materially higher threshold."""
        y, s = separable
        aggressive = threshold.select(y, s, c_fn=100, c_fp=1)["review"]
        balanced = threshold.select(y, s, c_fn=1, c_fp=1)["review"]
        assert aggressive < balanced


class TestSelect:
    def test_review_is_at_or_below_decline(self, separable):
        """If the bands invert, REVIEW becomes empty and the three-way decision
        silently collapses to two."""
        y, s = separable
        t = threshold.select(y, s)
        assert t["review"] <= t["decline"]

    def test_review_threshold_is_cost_optimal(self, separable):
        """The chosen point must beat its neighbours on the stated objective."""
        y, s = separable
        t = threshold.select(y, s)
        best = threshold.expected_cost(y, s, t["review"])
        for delta in (-0.05, -0.01, 0.01, 0.05):
            probe = np.clip(t["review"] + delta, 0.0, 1.0)
            assert best <= threshold.expected_cost(y, s, probe) + 1e-9

    def test_decline_threshold_achieves_its_precision_floor(self, separable):
        y, s = separable
        t = threshold.select(y, s, decline_min_precision=0.90)
        flagged = s >= t["decline"]
        if flagged.sum() > 0:
            assert y[flagged].mean() >= 0.90 - 1e-9

    def test_selection_records_its_own_assumptions(self, separable):
        """The 100:1 ratio is an assumption, not a measurement. It is carried in
        the output so the model card can state it rather than imply the number
        was derived."""
        y, s = separable
        t = threshold.select(y, s)
        assert t["cost_fn"] == 100.0
        assert t["cost_fp"] == 1.0
        assert t["decline_min_precision"] == 0.90

    def test_unreachable_precision_floor_does_not_crash(self):
        """A weak model must still produce usable thresholds; DECLINE simply ends
        up effectively disabled rather than the pipeline failing."""
        rng = np.random.default_rng(29)
        y = (rng.random(2000) < 0.05).astype(int)
        s = rng.random(2000)                      # pure noise
        t = threshold.select(y, s, decline_min_precision=0.99)
        assert 0.0 <= t["review"] <= 1.0
        assert t["decline"] >= t["review"]

    def test_split_with_no_positives_is_refused(self):
        """sklearn only warns here and would let select() return a
        confident-looking threshold derived from nothing. Since these thresholds
        decide ledger postings, refusing is the only safe behaviour."""
        y = np.zeros(100, dtype=int)
        s = np.linspace(0, 1, 100)
        with pytest.raises(ValueError, match="no positive labels"):
            threshold.select(y, s)

    def test_very_few_positives_warns_but_proceeds(self, caplog):
        """Thin but non-empty is a judgement call, not an error: warn loudly and
        let the caller decide."""
        rng = np.random.default_rng(31)
        y = np.zeros(500, dtype=int)
        y[rng.choice(500, 5, replace=False)] = 1
        s = rng.random(500)
        with caplog.at_level("WARNING"):
            threshold.select(y, s)
        assert any("unstable" in r.message.lower() or "provisional" in r.message.lower()
                   for r in caplog.records)


class TestDecide:
    @pytest.fixture
    def bands(self):
        return {"review": 0.30, "decline": 0.80}

    def test_three_way_mapping(self, bands):
        assert threshold.decide(0.10, bands) == "APPROVE"
        assert threshold.decide(0.50, bands) == "REVIEW"
        assert threshold.decide(0.90, bands) == "DECLINE"

    def test_boundaries_are_inclusive_lower(self, bands):
        """`>=` at each edge. Stated explicitly because the Java implementation
        must match exactly: an off-by-one on the boundary changes a posting."""
        assert threshold.decide(0.30, bands) == "REVIEW"
        assert threshold.decide(0.80, bands) == "DECLINE"

    def test_extremes(self, bands):
        assert threshold.decide(0.0, bands) == "APPROVE"
        assert threshold.decide(1.0, bands) == "DECLINE"

    def test_every_score_maps_to_exactly_one_decision(self, bands):
        valid = {"APPROVE", "REVIEW", "DECLINE"}
        for score in np.linspace(0, 1, 501):
            assert threshold.decide(float(score), bands) in valid

    def test_collapsed_bands_never_yield_review(self):
        """When the model cannot reach the precision floor the bands clamp equal.
        The result must still be well-defined -- REVIEW is simply unreachable."""
        bands = {"review": 0.5, "decline": 0.5}
        assert threshold.decide(0.49, bands) == "APPROVE"
        assert threshold.decide(0.50, bands) == "DECLINE"
