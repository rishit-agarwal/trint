package com.tip.scoring.features;

import java.util.Locale;

/**
 * Renders a raw source value as the string used to key frequency tables.
 *
 * <p>This tiny class is where the highest-probability parity bug lives, so the rules are stated
 * exactly and the Python twin ({@code tip_ml.features.canonical_key}) implements the same ones:
 *
 * <ul>
 *   <li>null / NaN → {@code __NULL__}
 *   <li>numeric with no fractional part → integer form, so {@code 1234.0} and {@code 1234} agree
 *   <li>anything else → trimmed, lowercased string
 * </ul>
 *
 * <p>The integral case is the one that actually bites. pandas reads {@code card1} as float64
 * because the column contains NaN, so a naive {@code str()} produces {@code "1234.0"} at training
 * time while Java's Avro map produces {@code "1234"} at serving time. Every lookup then misses and
 * silently falls to the UNSEEN bucket — the model keeps returning plausible probabilities, nothing
 * throws, and the scores are worthless.
 *
 * <p><b>On fractional values:</b> Python would render these with {@code repr(float)}, whose exact
 * output Java cannot reproduce in general ({@code repr(1e16)} is {@code '1e+16'};
 * {@code Double.toString} gives {@code "1.0E16"}). This is not a live risk: every encoder key in
 * the shipped spec is an integer string, a lowercase string, or {@code __NULL__} — verified, zero
 * fractional keys. A fractional value arriving at serving time therefore misses the table in both
 * languages and falls to the same fill, so the two agree regardless of formatting. The fractional
 * branch below exists to make that agreement explicit rather than accidental.
 */
public final class CanonicalKey {

    public static final String NULL_KEY = "__NULL__";

    private CanonicalKey() {}

    /** Canonicalise an arbitrary source value. */
    public static String of(Object value) {
        if (value == null) {
            return NULL_KEY;
        }
        if (value instanceof Number number) {
            return ofNumber(number.doubleValue());
        }
        if (value instanceof Boolean bool) {
            return bool.toString().toLowerCase(Locale.ROOT);
        }
        String text = value.toString().trim();
        if (text.isEmpty()) {
            // An empty cell is missing data, not the empty-string category.
            return NULL_KEY;
        }
        return text.toLowerCase(Locale.ROOT);
    }

    /** Canonicalise a numeric source value. */
    public static String ofNumber(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            return NULL_KEY;
        }
        if (value == Math.rint(value) && Math.abs(value) < 9.007199254740992E15) {
            // Integral and within the range where a double represents integers
            // exactly: render as a plain integer, matching Python's str(int(v)).
            return Long.toString((long) value);
        }
        // See the class note: fractional keys do not occur in the shipped spec,
        // so this only has to miss the table the same way Python's repr does.
        return Double.toString(value);
    }

    /**
     * Canonicalise using the declared source type.
     *
     * <p>A numeric column arriving as a string (as it does from an Avro string map) must still
     * canonicalise numerically, or {@code "1234.0"} would survive as a string key and miss.
     */
    public static String of(Object value, boolean numericSource) {
        if (!numericSource) {
            return of(value);
        }
        if (value == null) {
            return NULL_KEY;
        }
        if (value instanceof Number number) {
            return ofNumber(number.doubleValue());
        }
        String text = value.toString().trim();
        if (text.isEmpty()) {
            return NULL_KEY;
        }
        try {
            return ofNumber(Double.parseDouble(text));
        } catch (NumberFormatException e) {
            // Declared numeric but not parseable. Treat as missing rather than
            // throwing: the pipeline must never drop a transaction over one bad
            // field, and pandas' to_numeric(errors="coerce") does the same.
            return NULL_KEY;
        }
    }
}
