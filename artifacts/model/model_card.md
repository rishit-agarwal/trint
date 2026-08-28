# Model Card - Fraud Scoring (thin baseline)

- **Model version:** `xgb-thin-20260828-6d23e07`
- **Dataset:** ieee-fraud-detection
- **Trained at:** 2026-08-28T07:00:56.157037+00:00
- **Git SHA:** `6d23e07`
- **Algorithm:** XGBoost (`hist`), 1417 boosting rounds at best iteration, `scale_pos_weight`=27.43

## Data and split

Temporal split on `TransactionDT`, sorted ascending, cut 70 / 10 / 20. No shuffle and no k-fold on the time axis: a random split lets the model see transactions that occurred after those it is evaluated on, which inflates every metric.

| Split | Rows | Purpose |
|---|---|---|
| Train | 413,378 | Fit encoders and model |
| Validation | 59,053 | Early stopping, threshold selection |
| Test | 118,109 | Held out; streamed by the replay producer |

## Metrics (held-out test split)

| Metric | XGBoost | LR baseline |
|---|---|---|
| **PR-AUC** (headline) | **0.4633** | 0.1788 |
| Brier score | 0.05025 | 0.17899 |
| ROC-AUC (demoted) | 0.8922 | 0.8007 |

XGBoost PR-AUC is 2.59x the logistic-regression baseline.

**Accuracy is deliberately not reported.** At this base rate (3.44% positive) a model predicting "never fraud" scores 96.6%, and including that number invites the reader to anchor on it. ROC-AUC is shown but demoted for a related reason: the false-positive-rate denominator is dominated by the negative class, so it stays flattering even for a poor review queue.

### Recall at fixed precision

| Precision floor | Recall | Threshold |
|---|---|---|
| 0.50 | 0.4269 | 0.7589 |
| 0.90 | 0.1550 | 0.9888 |

### Precision@k (review-queue framing)

| k | Precision@k |
|---|---|
| 100 | 0.9200 |
| 500 | 0.8940 |
| 1000 | 0.8690 |

### At the operating (review) threshold

- Threshold: `0.058224`
- Precision 0.0787, recall 0.9203, F1 0.1451
- Flags 47,500 of 118,109 transactions (40.22% of traffic)
- TP 3,740 / FP 43,760 / FN 324

## Decision thresholds

| Threshold | Value | Basis |
|---|---|---|
| `t_review` | 0.058224 | Minimises `100*FN + 1*FP` on validation |
| `t_decline` | 0.969012 | First point sustaining precision >= 0.90 |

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
