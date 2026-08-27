"""End-to-end check of the ONNX conversion path on synthetic data.

This runs the real converter against the real installed XGBoost, so it catches the
version-pairing failures that are otherwise discovered days later with a 1.2 GB
dataset already downloaded and a training run already spent.

It is the Python half of the parity story. The Java half (`ParityTest`) consumes
the fixture this pipeline produces.
"""

from __future__ import annotations

import numpy as np
import onnxruntime as ort
import pytest
from onnxmltools.convert import convert_xgboost
from onnxmltools.convert.common.data_types import FloatTensorType
from xgboost import XGBClassifier

from tip_ml import features
from tip_ml.export_onnx import ROUNDTRIP_TOL, TARGET_OPSET


@pytest.fixture(scope="module")
def trained(request):
    """Train a small model on synthetic data and convert it, once per module."""
    rng = np.random.default_rng(7)
    from conftest import _make_frame  # noqa: PLC0415  (test-local helper)

    train_df = _make_frame(3000, rng)
    test_df = _make_frame(400, rng, start_dt=86_400 + 3000 * 137)

    spec = features.fit(train_df)
    X_train = features.transform(train_df, spec)
    X_test = features.transform(test_df, spec)
    y_train = train_df["isFraud"].to_numpy(int)

    model = XGBClassifier(
        tree_method="hist", n_estimators=60, max_depth=4, learning_rate=0.1,
        eval_metric="aucpr", random_state=42, n_jobs=2,
    )
    model.fit(X_train, y_train)

    onnx_model = convert_xgboost(
        model,
        initial_types=[("input", FloatTensorType([None, spec["nFeatures"]]))],
        target_opset=TARGET_OPSET,
    )
    return spec, model, onnx_model, X_test


def test_conversion_succeeds(trained):
    _spec, _model, onnx_model, _X = trained
    assert onnx_model is not None
    assert len(onnx_model.graph.output) >= 1


def test_input_shape_matches_spec(trained):
    spec, _model, onnx_model, _X = trained
    graph_input = onnx_model.graph.input[0]
    dims = graph_input.type.tensor_type.shape.dim
    assert dims[1].dim_value == spec["nFeatures"], (
        "ONNX input width must equal the spec's feature count, or Java will "
        "assemble a tensor the model cannot consume."
    )


def test_onnx_matches_python_scores(trained, tmp_path):
    """The conversion must not change the model. If this drifts, the numbers in
    the model card describe a model that is not the one being served."""
    _spec, model, onnx_model, X_test = trained
    path = tmp_path / "model.onnx"
    path.write_bytes(onnx_model.SerializeToString())

    sess = ort.InferenceSession(str(path), providers=["CPUExecutionProvider"])
    input_name = sess.get_inputs()[0].name
    outputs = [o.name for o in sess.get_outputs()]
    prob_output = outputs[1] if len(outputs) > 1 else outputs[0]

    py = model.predict_proba(X_test)[:, 1]
    got = np.asarray(sess.run([prob_output], {input_name: X_test.astype(np.float32)})[0])[:, 1]

    max_diff = float(np.max(np.abs(py - got)))
    assert max_diff < ROUNDTRIP_TOL, f"ONNX diverges from Python by {max_diff:.3e}"


def test_probabilities_output_is_a_plain_tensor(trained, tmp_path):
    """The probabilities output must stay a plain [N, 2] tensor.

    If a future converter version starts emitting a ZipMap here, ONNX Runtime's
    Java API surfaces it as a list of Maps per record, which defeats batched
    inference and silently changes the serving latency profile. Pin it."""
    _spec, _model, onnx_model, X_test = trained
    path = tmp_path / "model.onnx"
    path.write_bytes(onnx_model.SerializeToString())

    sess = ort.InferenceSession(str(path), providers=["CPUExecutionProvider"])
    input_name = sess.get_inputs()[0].name
    outputs = [o.name for o in sess.get_outputs()]
    assert "probabilities" in outputs, f"expected a probabilities output, got {outputs}"

    result = sess.run(["probabilities"], {input_name: X_test.astype(np.float32)})[0]

    assert isinstance(result, np.ndarray), (
        f"Expected a dense tensor, got {type(result).__name__} -- this is the "
        "ZipMap regression the test exists to catch."
    )
    assert result.shape == (len(X_test), 2)
    assert result.dtype == np.float32


def test_batching_is_equivalent_to_single_row(trained, tmp_path):
    """The serving path assembles one [batch, n] tensor per Kafka poll. Batched
    inference must produce byte-identical scores to per-record inference, or the
    measured p99 and the measured decisions come from different systems."""
    _spec, _model, onnx_model, X_test = trained
    path = tmp_path / "model.onnx"
    path.write_bytes(onnx_model.SerializeToString())

    sess = ort.InferenceSession(str(path), providers=["CPUExecutionProvider"])
    input_name = sess.get_inputs()[0].name
    outputs = [o.name for o in sess.get_outputs()]
    prob_output = outputs[1] if len(outputs) > 1 else outputs[0]

    batched = np.asarray(
        sess.run([prob_output], {input_name: X_test[:32].astype(np.float32)})[0])[:, 1]
    single = np.array([
        np.asarray(sess.run([prob_output],
                            {input_name: X_test[i:i + 1].astype(np.float32)})[0])[0, 1]
        for i in range(32)
    ])
    np.testing.assert_allclose(batched, single, atol=1e-7)
