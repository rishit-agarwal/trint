> [!WARNING]
> **This model was trained on SYNTHETIC data.** The metrics below describe a
> generated distribution, not the IEEE-CIS dataset. They exist to exercise the
> serving contract end to end and must never be quoted in the README, a CV, or
> anywhere else. Re-run the pipeline against the real dataset before reporting
> anything.


# Model Card - Fraud Scoring (thin baseline)

- **Model version:** `synthetic-20260827-unknown`
- **Dataset:** synthetic
- **Trained at:** 2026-08-27T23:42:49.671567+00:00
- **Git SHA:** `unknown`
- **Algorithm:** XGBoost (`hist`), 50 boosting rounds at best iteration, `scale_pos_weight`=21.19

## Data and split

Temporal split on `TransactionDT`, sorted ascending, cut 70 / 10 / 20. No shuffle and no k-fold on the time axis: a random split lets the model see transactions that occurred after those it is evaluated on, which inflates every metric.

| Split | Rows | Purpose |
|---|---|---|
| Train | 28,000 | Fit encoders and model |
| Validation | 4,000 | Early stopping, threshold selection |
| Test | 8,000 | Held out; streamed by the replay producer |

## Metrics (held-out test split)

| Metric | XGBoost | LR baseline |
|---|---|---|
| **PR-AUC** (headline) | **0.1147** | 0.0882 |
| Brier score | 0.16896 | 0.21665 |
| ROC-AUC (demoted) | 0.7341 | 0.7124 |

XGBoost PR-AUC is 1.30x the logistic-regression baseline.

**Accuracy is deliberately not reported.** At this base rate (4.12% positive) a model predicting "never fraud" scores 95.9%, and including that number invites the reader to anchor on it. ROC-AUC is shown but demoted for a related reason: the false-positive-rate denominator is dominated by the negative class, so it stays flattering even for a poor review queue.

### Recall at fixed precision

| Precision floor | Recall | Threshold |
|---|---|---|
| 0.50 | 0.0000 | nan |
| 0.90 | 0.0000 | nan |

### Precision@k (review-queue framing)

| k | Precision@k |
|---|---|
| 100 | 0.2300 |
| 500 | 0.1440 |
| 1000 | 0.1200 |

### At the operating (review) threshold

- Threshold: `0.190363`
- Precision 0.0482, recall 0.9697, F1 0.0919
- Flags 6,637 of 8,000 transactions (82.96% of traffic)
- TP 320 / FP 6,317 / FN 10

## Decision thresholds

| Threshold | Value | Basis |
|---|---|---|
| `t_review` | 0.190363 | Minimises `100*FN + 1*FP` on validation |
| `t_decline` | 0.841977 | First point sustaining precision >= 0.90 |

Mapping to ledger postings:

| Score band | Decision | Debit | Credit |
|---|---|---|---|
| `>= t_decline` | DECLINE | customer | FRAUD_RESERVE |
| `[t_review, t_decline)` | REVIEW | customer | SUSPENSE |
| `< t_review` | APPROVE | customer | merchant |

The 100:1 false-negative to false-positive cost ratio is **an assumption, not a measurement**. In a real deployment it comes from the business: chargeback cost, recovery rate, analyst-hours per review, and the lifetime cost of falsely declining a genuine customer. Substitute your own and re-run `tip_ml.threshold`.

## Serving

The ONNX graph contains the **model only**. Feature engineering lives in `features.py` and its Java twin, both driven by the ordered feature list in `feature_spec.json`; the Java side never hardcodes feature order. Python/Java scoring parity is asserted to 1e-5 by a build-failing test over 10,000 held-out rows.

## Known limitations

- Thin baseline feature set. No UID aggregates, no V-block correlation clustering, no hyperparameter search. These are a later pass behind an unchanged `feature_spec.json` contract.
- No SMOTE or other synthetic oversampling: it interpolates between transactions that never coexisted, and changes score calibration without adding information. Calibration matters here because the threshold drives a ledger posting.
- Trained once, offline, and frozen. There is no online learning, no feature store, and no drift retraining loop.
- Missing values use an explicit sentinel fill rather than XGBoost's native missing-value handling. That is slightly worse modelling, traded for a guarantee that Python and ONNX walk identical tree paths.
