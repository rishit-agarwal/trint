"""Export the trained XGBoost model to ONNX and verify it round-trips.

The exported graph contains the **model only**. Feature engineering stays in
`features.py` and its Java twin, driven by `feature_spec.json`. Putting the
preprocessing inside the graph would hide a feature-order bug behind an opaque
blob; keeping it out means the parity test in `parity_fixture.py` exercises the
Java assembler for real.

This module also stamps the ONNX input/output names and the positive-class column
index into `feature_spec.json`, so the Java side looks them up rather than
hardcoding strings that change when the converter version changes.
"""

from __future__ import annotations

import json
import logging

import joblib
import numpy as np
import onnx
import onnxruntime as ort
from onnxmltools.convert import convert_xgboost
from onnxmltools.convert.common.data_types import FloatTensorType

from . import config, features
from .split import load_split

log = logging.getLogger(__name__)

TARGET_OPSET = 15

# The tolerance the Python-side round-trip must hold. Tighter than the 1e-5 the
# Java parity gate uses, because this comparison shares a feature matrix and so
# isolates conversion error alone.
ROUNDTRIP_TOL = 1e-6


def export() -> dict:
    spec = json.loads(config.FEATURE_SPEC.read_text(encoding="utf-8"))
    n_features = int(spec["nFeatures"])

    model = joblib.load(config.ARTIFACT_DIR / "xgb.joblib")

    log.info("Converting XGBoost -> ONNX (opset %d, input [None, %d])",
             TARGET_OPSET, n_features)
    initial_types = [("input", FloatTensorType([None, n_features]))]
    # Note: onnxmltools' XGBoost converter takes no `options` argument and emits
    # `probabilities` as a plain [N, 2] float tensor already. skl2onnx's sklearn
    # converters differ here -- they apply a ZipMap that surfaces through the
    # ONNX Runtime Java API as a list of Maps per record, which defeats batching.
    # `test_probabilities_output_is_a_plain_tensor` pins the behaviour we rely on.
    onnx_model = convert_xgboost(
        model,
        initial_types=initial_types,
        target_opset=TARGET_OPSET,
    )

    onnx.save_model(onnx_model, config.MODEL_ONNX)
    size_mb = config.MODEL_ONNX.stat().st_size / 1e6
    log.info("Wrote %s (%.1f MB)", config.MODEL_ONNX, size_mb)

    # --- Discover I/O names from the saved graph rather than assuming them. ---
    sess = ort.InferenceSession(str(config.MODEL_ONNX),
                                providers=["CPUExecutionProvider"])
    input_name = sess.get_inputs()[0].name
    output_names = [o.name for o in sess.get_outputs()]
    log.info("ONNX inputs: %s   outputs: %s", input_name, output_names)

    # The converter emits [label, probabilities]; we want the probabilities
    # tensor, positive class in column 1.
    prob_output = output_names[1] if len(output_names) > 1 else output_names[0]

    # --- Round-trip verification on real held-out rows. ---
    test_df = load_split("test").head(5000)
    X = features.transform(test_df, spec)

    py_scores = model.predict_proba(X)[:, 1]
    onnx_out = sess.run([prob_output], {input_name: X.astype(np.float32)})[0]
    onnx_scores = np.asarray(onnx_out)[:, 1]

    max_diff = float(np.max(np.abs(py_scores - onnx_scores)))
    log.info("Python vs ONNX round-trip max |diff| = %.3e over %d rows",
             max_diff, len(X))
    if max_diff > ROUNDTRIP_TOL:
        raise AssertionError(
            f"ONNX conversion diverges from the Python model by {max_diff:.3e} "
            f"(tolerance {ROUNDTRIP_TOL:.0e}). The exported model is not the model "
            "that was evaluated; do not ship it."
        )

    spec["onnx"] = {
        "inputName": input_name,
        "probabilityOutputName": prob_output,
        "outputNames": output_names,
        "positiveClassIndex": 1,
        "opset": TARGET_OPSET,
        "modelSizeBytes": config.MODEL_ONNX.stat().st_size,
        "roundTripMaxDiff": max_diff,
    }
    config.FEATURE_SPEC.write_text(json.dumps(spec, indent=2), encoding="utf-8", newline="\n")
    log.info("Updated %s with ONNX I/O metadata.", config.FEATURE_SPEC)

    return spec["onnx"]


if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO, format="%(levelname)s %(message)s")
    export()
