package com.tip.scoring.features;

import com.tip.scoring.spec.FeatureSpec;
import com.tip.scoring.spec.FeatureSpec.FeatureDef;
import java.util.List;
import java.util.Map;

/**
 * Builds the model input tensor from raw source fields, driven entirely by {@link FeatureSpec}.
 *
 * <p>This is the Java twin of {@code tip_ml.features.transform}. The two are proven equivalent by
 * {@code ParityTest}, which scores 10,000 held-out rows through both and requires agreement to
 * 1e-5. Without that gate, "the model is served in-process" would be an unverified claim.
 *
 * <p>Two properties the implementation must preserve, both asserted by tests:
 *
 * <ul>
 *   <li><b>Row independence.</b> No feature may depend on other rows in the batch, or the service
 *       would score differently under different batch sizes — and the offline metrics would then
 *       describe a different system than the one running.
 *   <li><b>No NaN or infinity reaches the model.</b> Every op has an explicit fill. XGBoost's
 *       native missing-value handling exports to ONNX as branch metadata that behaves differently
 *       across runtimes, so the pipeline removes missingness before inference rather than asking
 *       two runtimes to agree about it.
 * </ul>
 */
public final class FeatureAssembler {

    private final FeatureSpec spec;

    public FeatureAssembler(FeatureSpec spec) {
        this.spec = spec;
    }

    /** A single transaction's raw source fields, keyed by original dataset column name. */
    @FunctionalInterface
    public interface SourceRow {
        /** Returns a {@link Number}, a {@link String}, or null when absent or missing. */
        Object get(String column);

        static SourceRow of(Map<String, ?> fields) {
            return fields::get;
        }
    }

    /** Assemble one row into a float vector in spec order. */
    public float[] assemble(SourceRow row) {
        List<FeatureDef> features = spec.features();
        float[] out = new float[features.size()];
        for (int i = 0; i < features.size(); i++) {
            double value = apply(features.get(i), row);
            if (!Double.isFinite(value)) {
                // Defence in depth: a non-finite value here would diverge between
                // Python and ONNX rather than fail, so refuse it loudly instead.
                throw new IllegalStateException(
                        "Feature '" + features.get(i).name() + "' produced a non-finite value ("
                                + value + "); every op must have an explicit fill");
            }
            out[i] = (float) value;
        }
        return out;
    }

    /** Assemble a batch into the flat {@code [rows * nFeatures]} buffer ONNX Runtime expects. */
    public float[] assembleBatch(List<SourceRow> rows) {
        int width = spec.featureCount();
        float[] flat = new float[rows.size() * width];
        for (int r = 0; r < rows.size(); r++) {
            System.arraycopy(assemble(rows.get(r)), 0, flat, r * width, width);
        }
        return flat;
    }

    // ----------------------------------------------------------------- ops

    private double apply(FeatureDef f, SourceRow row) {
        return switch (f.op()) {
            case RAW -> {
                Double v = numeric(row.get(f.source()));
                yield v == null ? f.fill() : v;
            }
            case LOG1P -> {
                Double v = numeric(row.get(f.source()));
                // log1p is undefined at x <= -1. The amount column is
                // non-negative, but guard so a malformed row degrades to the
                // fill rather than to NaN.
                yield (v == null || v <= -1.0) ? f.fill() : Math.log1p(v);
            }
            case CENTS_FRACTION -> {
                Double v = numeric(row.get(f.source()));
                yield v == null ? f.fill() : v - Math.floor(v);
            }
            case TIME_SIN, TIME_COS -> {
                Double v = numeric(row.get(f.source()));
                if (v == null) {
                    yield f.fill();
                }
                double period = f.period();
                // Floor-mod, matching Python's %, which differs from Java's
                // remainder operator for negative operands.
                double bucket = floorMod(Math.floor(v / f.divisor()), period);
                double angle = 2.0 * Math.PI * bucket / period;
                yield f.op() == com.tip.scoring.spec.FeatureOp.TIME_SIN
                        ? Math.sin(angle)
                        : Math.cos(angle);
            }
            case ONE_HOT -> {
                String key = CanonicalKey.of(row.get(f.source()), f.isNumericSource());
                yield key.equals(f.category()) ? 1.0 : 0.0;
            }
            case FREQ -> {
                String key = CanonicalKey.of(row.get(f.source()), f.isNumericSource());
                Double hit = spec.encoder(f.encoder()).get(key);
                // Unseen categories fall to the fill rather than being dropped,
                // so a merchant first seen in production still scores.
                yield hit == null ? f.fill() : hit;
            }
            case EMAIL_FAMILY -> {
                Object raw = row.get(f.source());
                String key = CanonicalKey.of(raw);
                if (CanonicalKey.NULL_KEY.equals(key)) {
                    yield f.fill();
                }
                Double hit = spec.encoder(f.encoder()).get(key);
                yield hit == null ? f.unseen() : hit;
            }
            case EMAIL_MATCH -> {
                Map<String, Double> table = spec.encoder(f.encoder());
                String leftKey = CanonicalKey.of(row.get(f.sources().get(0)));
                String rightKey = CanonicalKey.of(row.get(f.sources().get(1)));
                if (CanonicalKey.NULL_KEY.equals(leftKey)
                        || CanonicalKey.NULL_KEY.equals(rightKey)) {
                    // Unknown on either side is not a mismatch; it is unknown.
                    yield f.fill();
                }
                double left = table.getOrDefault(leftKey, f.unseen());
                double right = table.getOrDefault(rightKey, f.unseen());
                yield left == right ? 1.0 : 0.0;
            }
            case IS_PRESENT -> isMissing(row.get(f.source())) ? 0.0 : 1.0;
            case NULL_COUNT -> {
                int nulls = 0;
                for (String column : f.sources()) {
                    if (isMissing(row.get(column))) {
                        nulls++;
                    }
                }
                yield nulls;
            }
        };
    }

    // ------------------------------------------------------------- helpers

    /** Python's {@code %} semantics: the result carries the sign of the divisor. */
    private static double floorMod(double value, double period) {
        double r = value % period;
        return r < 0 ? r + period : r;
    }

    /**
     * Missing means absent, null, empty, or non-finite — all of which pandas reads as NaN, so all
     * of which must behave identically here.
     */
    private static boolean isMissing(Object value) {
        if (value == null) {
            return true;
        }
        if (value instanceof Number number) {
            double d = number.doubleValue();
            return Double.isNaN(d) || Double.isInfinite(d);
        }
        return value.toString().trim().isEmpty();
    }

    /** Coerce to a double, or null when the value is missing or unparseable. */
    private static Double numeric(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            double d = number.doubleValue();
            return (Double.isNaN(d) || Double.isInfinite(d)) ? null : d;
        }
        String text = value.toString().trim();
        if (text.isEmpty()) {
            return null;
        }
        try {
            double d = Double.parseDouble(text);
            return (Double.isNaN(d) || Double.isInfinite(d)) ? null : d;
        } catch (NumberFormatException e) {
            // Mirrors pandas to_numeric(errors="coerce"): unparseable is missing,
            // not an error. A single bad field must not drop a transaction.
            return null;
        }
    }
}
