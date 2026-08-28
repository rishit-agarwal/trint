package com.tip.scoring.service;

import com.tip.avro.RawTransaction;
import com.tip.scoring.features.FeatureAssembler.SourceRow;
import java.util.Map;

/**
 * Adapts an Avro {@link RawTransaction} to the loosely-typed view the feature assembler consumes.
 *
 * <p>Source columns travel in two maps keyed by their original dataset column name —
 * {@code cardFeatures} for string-valued columns, {@code numericFeatures} for numeric ones. That
 * shape is deliberate: the feature spec can gain or drop columns without a schema change, so
 * retraining does not require a coordinated Avro migration across every service.
 *
 * <p>Numeric lookups are tried first. The two maps are disjoint in practice, but ordering them
 * makes the behaviour deterministic if that ever stops being true.
 */
final class AvroSourceRow implements SourceRow {

    private final Map<String, Double> numeric;
    private final Map<String, String> text;

    private AvroSourceRow(Map<String, Double> numeric, Map<String, String> text) {
        this.numeric = numeric;
        this.text = text;
    }

    static SourceRow of(RawTransaction tx) {
        Map<String, Double> numeric = tx.getNumericFeatures();
        Map<String, String> text = tx.getCardFeatures();
        return new AvroSourceRow(
                numeric == null ? Map.of() : numeric,
                text == null ? Map.of() : text);
    }

    @Override
    public Object get(String column) {
        Double n = numeric.get(column);
        if (n != null) {
            return n;
        }
        // A key present with a null value and a key that is absent both mean
        // "missing" here, which matches how pandas read the training data.
        return text.get(column);
    }
}
