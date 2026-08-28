package com.tip.scoring.spec;

/**
 * The closed set of feature operations, mirroring {@code tip_ml.features}.
 *
 * <p>Deliberately small. Every op added here is an op that must be implemented twice — once in
 * Python and once in Java — and proven equivalent by the parity gate. The bar for adding one is
 * "no existing op works", not "this would be tidier".
 *
 * <p>Keeping the set closed is also what makes the spec portable: a JSON document naming these
 * operations is fully executable by either language, whereas a serialised sklearn pipeline is
 * executable only by Python.
 */
public enum FeatureOp {

    /** Numeric passthrough. */
    RAW(true, false),

    /** {@code log1p(x)}; falls to the fill for x <= -1 or missing. */
    LOG1P(true, false),

    /** {@code x - floor(x)} — the cents part of an amount. */
    CENTS_FRACTION(true, false),

    /** Train-set relative frequency of the category; unseen values fall to the fill. */
    FREQ(true, false),

    /** 1.0 when the canonical value equals a fixed category, else 0.0. */
    ONE_HOT(true, false),

    /** 1.0 when the source is non-null. Missingness is itself signal. */
    IS_PRESENT(true, false),

    /** Count of nulls across a named set of columns. */
    NULL_COUNT(false, true),

    /** Cyclical encoding of a time-derived bucket, so hour 23 sits next to hour 00. */
    TIME_SIN(true, false),
    TIME_COS(true, false),

    /** Email domain mapped to a provider-family code. */
    EMAIL_FAMILY(true, false),

    /** 1.0 when payer and recipient domains share a provider family. */
    EMAIL_MATCH(false, true);

    private final boolean requiresSource;
    private final boolean requiresSources;

    FeatureOp(boolean requiresSource, boolean requiresSources) {
        this.requiresSource = requiresSource;
        this.requiresSources = requiresSources;
    }

    /** True when the op reads a single named column. */
    public boolean requiresSource() {
        return requiresSource;
    }

    /** True when the op reads a list of columns. */
    public boolean requiresSources() {
        return requiresSources;
    }
}
