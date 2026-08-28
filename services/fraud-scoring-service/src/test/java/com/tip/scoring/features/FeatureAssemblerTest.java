package com.tip.scoring.features;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tip.scoring.features.FeatureAssembler.SourceRow;
import com.tip.scoring.spec.FeatureSpec;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

/**
 * Unit tests for the Java feature assembler.
 *
 * <p>{@code ParityTest} proves Java and Python agree on 10,000 real transactions. That is the
 * strong evidence, but it only covers inputs the held-out split happens to contain. These tests
 * cover the shapes it may not: an entirely empty record, a field absent rather than null, a
 * category first seen in production, a numeric arriving as a string from an Avro map.
 *
 * <p>Those are exactly the cases that appear first in production and never in a fixture.
 */
@EnabledIf("specPresent")
class FeatureAssemblerTest {

    private static FeatureSpec spec;
    private static FeatureAssembler assembler;

    static Path artefactDir() {
        String configured = System.getProperty("tip.artifacts.dir");
        return configured != null ? Path.of(configured) : Path.of("../../artifacts/model");
    }

    @SuppressWarnings("unused") // referenced by @EnabledIf
    static boolean specPresent() {
        return Files.exists(artefactDir().resolve("feature_spec.json"));
    }

    @BeforeAll
    static void load() {
        spec = FeatureSpec.load(artefactDir().resolve("feature_spec.json"));
        assembler = new FeatureAssembler(spec);
    }

    private static SourceRow row(Map<String, Object> fields) {
        return SourceRow.of(fields);
    }

    private static Map<String, Object> baseRow() {
        Map<String, Object> m = new HashMap<>();
        m.put("TransactionAmt", 68.5);
        m.put("TransactionDT", 86400.0 * 3 + 3600 * 14);
        m.put("ProductCD", "W");
        m.put("card1", 13926.0);
        m.put("card4", "visa");
        m.put("card6", "debit");
        m.put("P_emaildomain", "gmail.com");
        m.put("R_emaildomain", "gmail.com");
        return m;
    }

    private double featureValue(Map<String, Object> fields, String featureName) {
        float[] v = assembler.assemble(row(fields));
        int idx = spec.featureNames().indexOf(featureName);
        assertThat(idx).as("feature %s exists in the spec", featureName).isNotNegative();
        return v[idx];
    }

    @Nested
    @DisplayName("Robustness")
    class Robustness {

        @Test
        @DisplayName("an entirely empty record still produces a full, finite vector")
        void emptyRecordScores() {
            // A transaction missing every optional field must still score. The
            // pipeline may never drop a transaction because its data is thin.
            float[] v = assembler.assemble(row(Map.of()));
            assertThat(v).hasSize(spec.featureCount());
            for (float f : v) {
                assertThat(Float.isFinite(f)).isTrue();
            }
        }

        @Test
        @DisplayName("an absent field behaves identically to an explicit null")
        void absentEqualsNull() {
            // At runtime a field is absent from the Avro map; in the fixture it
            // is an explicit JSON null. These must not diverge.
            Map<String, Object> withNull = baseRow();
            withNull.put("card2", null);
            Map<String, Object> without = baseRow();
            without.remove("card2");

            assertThat(assembler.assemble(row(withNull)))
                    .isEqualTo(assembler.assemble(row(without)));
        }

        @Test
        @DisplayName("an empty string is treated as missing, not as a category")
        void emptyStringIsMissing() {
            Map<String, Object> empty = baseRow();
            empty.put("card4", "  ");
            Map<String, Object> nulled = baseRow();
            nulled.put("card4", null);

            assertThat(featureValue(empty, "card4_freq"))
                    .isEqualTo(featureValue(nulled, "card4_freq"));
        }

        @Test
        @DisplayName("an unparseable numeric degrades to missing rather than throwing")
        void unparseableNumericIsMissing() {
            // Mirrors pandas to_numeric(errors="coerce"). One malformed field
            // must not cost the whole transaction.
            Map<String, Object> bad = baseRow();
            bad.put("TransactionAmt", "not-a-number");
            float[] v = assembler.assemble(row(bad));
            for (float f : v) {
                assertThat(Float.isFinite(f)).isTrue();
            }
        }

        @Test
        @DisplayName("NaN and infinity in a source field are treated as missing")
        void nonFiniteInputIsMissing() {
            Map<String, Object> nan = baseRow();
            nan.put("TransactionAmt", Double.NaN);
            Map<String, Object> nulled = baseRow();
            nulled.put("TransactionAmt", null);
            assertThat(featureValue(nan, "amt_raw")).isEqualTo(featureValue(nulled, "amt_raw"));

            Map<String, Object> inf = baseRow();
            inf.put("TransactionAmt", Double.POSITIVE_INFINITY);
            assertThat(featureValue(inf, "amt_raw")).isEqualTo(featureValue(nulled, "amt_raw"));
        }
    }

    @Nested
    @DisplayName("Canonical keys")
    class CanonicalKeys {

        @Test
        @DisplayName("an integral double keys identically to an integer and to its string form")
        void integralFormsAgree() {
            // The bug this guards: pandas reads card1 as float64 because the
            // column contains NaN, so the training-time key is "13926" via
            // str(int(v)) while a naive Java toString gives "13926.0".
            Map<String, Object> asDouble = baseRow();
            asDouble.put("card1", 13926.0);
            Map<String, Object> asInt = baseRow();
            asInt.put("card1", 13926);
            Map<String, Object> asString = baseRow();
            asString.put("card1", "13926");

            double d = featureValue(asDouble, "card1_freq");
            assertThat(featureValue(asInt, "card1_freq")).isEqualTo(d);
            assertThat(featureValue(asString, "card1_freq")).isEqualTo(d);
        }

        @Test
        @DisplayName("a numeric arriving as a string from an Avro map still resolves")
        void numericAsStringResolves() {
            // Avro carries these in a Map<String,String>, so the serving path
            // genuinely sees "13926.0" as text.
            Map<String, Object> fields = baseRow();
            fields.put("card1", "13926.0");
            assertThat(featureValue(fields, "card1_freq"))
                    .isEqualTo(featureValue(baseRow(), "card1_freq"));
        }

        @Test
        @DisplayName("categories are matched case-insensitively and trimmed")
        void categoriesAreNormalised() {
            Map<String, Object> messy = baseRow();
            messy.put("card4", "  VISA ");
            assertThat(featureValue(messy, "card4_freq"))
                    .isEqualTo(featureValue(baseRow(), "card4_freq"));
        }

        @Test
        @DisplayName("a category unseen in training falls back instead of throwing")
        void unseenCategoryFallsBack() {
            // A merchant or card scheme that first appears in production must
            // still score. Dropping it would lose a transaction.
            Map<String, Object> novel = baseRow();
            novel.put("card4", "a-scheme-that-did-not-exist-at-training-time");
            assertThat(featureValue(novel, "card4_freq")).isEqualTo(0.0);
        }
    }

    @Nested
    @DisplayName("Operations")
    class Operations {

        @Test
        @DisplayName("cents fraction extracts the sub-unit part")
        void centsFraction() {
            Map<String, Object> f = baseRow();
            f.put("TransactionAmt", 10.25);
            assertThat(featureValue(f, "amt_cents")).isCloseTo(0.25, org.assertj.core.data.Offset.offset(1e-5));
        }

        @Test
        @DisplayName("log1p matches the mathematical definition")
        void log1p() {
            Map<String, Object> f = baseRow();
            f.put("TransactionAmt", 99.0);
            assertThat(featureValue(f, "amt_log1p"))
                    .isCloseTo((float) Math.log1p(99.0), org.assertj.core.data.Offset.offset(1e-5));
        }

        @Test
        @DisplayName("hour 23 and hour 00 are adjacent in the cyclical encoding")
        void cyclicalTimeWraps() {
            // The entire reason for sin/cos rather than a raw bucket index.
            Map<String, Object> h23 = baseRow();
            h23.put("TransactionDT", 23.0 * 3600);
            Map<String, Object> h00 = baseRow();
            h00.put("TransactionDT", 0.0);

            double sin23 = featureValue(h23, "hour_sin");
            double cos23 = featureValue(h23, "hour_cos");
            double sin00 = featureValue(h00, "hour_sin");
            double cos00 = featureValue(h00, "hour_cos");

            double distance = Math.hypot(sin23 - sin00, cos23 - cos00);
            assertThat(distance).isLessThan(0.6);
        }

        @Test
        @DisplayName("hour 24 wraps exactly onto hour 00")
        void hour24EqualsHour0() {
            Map<String, Object> h24 = baseRow();
            h24.put("TransactionDT", 24.0 * 3600);
            Map<String, Object> h00 = baseRow();
            h00.put("TransactionDT", 0.0);
            assertThat(featureValue(h24, "hour_sin"))
                    .isCloseTo(featureValue(h00, "hour_sin"), org.assertj.core.data.Offset.offset(1e-6));
        }

        @Test
        @DisplayName("one-hot flags are mutually exclusive")
        void oneHotIsExclusive() {
            float[] v = assembler.assemble(row(baseRow()));
            List<String> names = spec.featureNames();
            double sum = 0;
            for (int i = 0; i < names.size(); i++) {
                if (names.get(i).startsWith("productcd_")) {
                    sum += v[i];
                }
            }
            assertThat(sum).isEqualTo(1.0);
        }

        @Test
        @DisplayName("email match flags agreement, disagreement, and unknown distinctly")
        void emailMatch() {
            Map<String, Object> same = baseRow();
            assertThat(featureValue(same, "email_match")).isEqualTo(1.0);

            Map<String, Object> different = baseRow();
            different.put("R_emaildomain", "yahoo.com");
            assertThat(featureValue(different, "email_match")).isEqualTo(0.0);

            // Unknown on one side is not a mismatch; it is unknown.
            Map<String, Object> unknown = baseRow();
            unknown.put("R_emaildomain", null);
            assertThat(featureValue(unknown, "email_match"))
                    .isEqualTo((float) spec.missingFill());
        }

        @Test
        @DisplayName("null count rises as fields go missing")
        void nullCountRises() {
            double dense = featureValue(baseRow(), "null_count");
            double sparse = featureValue(Map.of("TransactionAmt", 10.0), "null_count");
            assertThat(sparse).isGreaterThan(dense);
        }
    }

    @Nested
    @DisplayName("Batching")
    class Batching {

        @Test
        @DisplayName("batch assembly equals per-row assembly, concatenated")
        void batchMatchesSingle() {
            // Row independence: if any feature depended on other rows in the
            // batch, the service would score differently at different batch
            // sizes and the offline metrics would describe a different system.
            List<SourceRow> rows = List.of(row(baseRow()), row(Map.of()), row(baseRow()));
            float[] batched = assembler.assembleBatch(rows);

            int width = spec.featureCount();
            assertThat(batched).hasSize(rows.size() * width);
            for (int r = 0; r < rows.size(); r++) {
                float[] single = assembler.assemble(rows.get(r));
                for (int c = 0; c < width; c++) {
                    assertThat(batched[r * width + c]).isEqualTo(single[c]);
                }
            }
        }

        @Test
        @DisplayName("an empty batch is not an error")
        void emptyBatch() {
            assertThat(assembler.assembleBatch(List.of())).isEmpty();
        }
    }

    @Nested
    @DisplayName("Spec contract")
    class SpecContract {

        @Test
        @DisplayName("decision bands mirror the Python reference implementation")
        void decisionBands() {
            FeatureSpec.Thresholds t = spec.thresholds();
            assertThat(t.decide(t.decline())).isEqualTo("DECLINE");
            assertThat(t.decide(t.review())).isEqualTo("REVIEW");
            assertThat(t.decide(Math.max(0.0, t.review() - 1e-9))).isEqualTo("APPROVE");
            assertThat(t.decide(1.0)).isEqualTo("DECLINE");
            assertThat(t.decide(0.0)).isEqualTo("APPROVE");
        }

        @Test
        @DisplayName("inverted thresholds are rejected at construction")
        void invertedThresholdsRejected() {
            assertThatThrownBy(() -> new FeatureSpec.Thresholds(0.9, 0.1))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("REVIEW");
        }

        @Test
        @DisplayName("the spec exposes provenance for the model card and metrics")
        void provenanceExposed() {
            assertThat(spec.modelVersion()).isNotBlank();
            assertThat(spec.featureCount()).isPositive();
            assertThat(spec.featureNames()).hasSize(spec.featureCount());
        }
    }
}
