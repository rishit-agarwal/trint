package com.tip.scoring;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tip.scoring.features.FeatureAssembler;
import com.tip.scoring.features.FeatureAssembler.SourceRow;
import com.tip.scoring.onnx.OnnxScorer;
import com.tip.scoring.spec.FeatureSpec;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

/**
 * The Python→Java parity gate. <b>Build-failing by design.</b>
 *
 * <p>Without this test, "the model is served in-process" is an unverified claim. With it, the
 * claim is measured: 10,000 held-out transactions are scored by the Python pipeline at training
 * time and by this Java path at build time, and the two must agree to 1e-5.
 *
 * <p>The fixture holds <b>raw source fields</b>, not a pre-assembled tensor. That is the whole
 * point: handing Java a finished feature matrix would test ONNX Runtime, and ONNX Runtime is not
 * where the bug will be. The bug will be a frequency-table key that formats as {@code "1234.0"} in
 * one language and {@code "1234"} in the other, quietly routing every lookup to the UNSEEN bucket
 * while the model returns entirely plausible-looking scores.
 *
 * <p>Skipped — not failed — when the artefacts are absent, so a fresh clone that has not run the
 * pipeline still builds.
 */
@EnabledIf("artefactsPresent")
class ParityTest {

    /** The tolerance the PRD specifies for Python↔Java agreement. */
    private static final double TOLERANCE = 1e-5;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static FeatureSpec spec;
    private static FeatureAssembler assembler;
    private static OnnxScorer scorer;
    private static List<SourceRow> rows;
    private static List<String> transactionIds;
    private static double[] expectedScores;

    static Path artefactDir() {
        String configured = System.getProperty("tip.artifacts.dir");
        return configured != null ? Path.of(configured) : Path.of("../../artifacts/model");
    }

    @SuppressWarnings("unused") // referenced by @EnabledIf
    static boolean artefactsPresent() {
        Path dir = artefactDir();
        return Files.exists(dir.resolve("feature_spec.json"))
                && Files.exists(dir.resolve("model.onnx"))
                && Files.exists(dir.resolve("parity/rows.jsonl"))
                && Files.exists(dir.resolve("parity/expected_scores.csv"));
    }

    @BeforeAll
    static void load() throws IOException {
        Path dir = artefactDir();
        spec = FeatureSpec.load(dir.resolve("feature_spec.json"));
        assembler = new FeatureAssembler(spec);
        scorer = new OnnxScorer(dir.resolve("model.onnx"), spec, 2);

        rows = new ArrayList<>();
        transactionIds = new ArrayList<>();
        for (String line : Files.readAllLines(dir.resolve("parity/rows.jsonl"))) {
            if (line.isBlank()) {
                continue;
            }
            JsonNode node = MAPPER.readTree(line);
            transactionIds.add(node.path("transactionId").asText());
            rows.add(SourceRow.of(toFieldMap(node.path("fields"))));
        }

        List<String> scoreLines = Files.readAllLines(dir.resolve("parity/expected_scores.csv"));
        expectedScores = new double[scoreLines.size() - 1]; // skip header
        for (int i = 1; i < scoreLines.size(); i++) {
            String[] parts = scoreLines.get(i).split(",", 2);
            expectedScores[i - 1] = Double.parseDouble(parts[1].trim());
        }
    }

    @AfterAll
    static void closeScorer() {
        if (scorer != null) {
            scorer.close();
        }
    }

    /**
     * Convert a JSON object into the loosely-typed field map the assembler consumes.
     *
     * <p>JSON null becomes a Java null, mirroring how an absent Avro map entry behaves at runtime.
     */
    private static Map<String, Object> toFieldMap(JsonNode fields) {
        Map<String, Object> map = new LinkedHashMap<>();
        fields.fields().forEachRemaining(entry -> {
            JsonNode v = entry.getValue();
            Object value;
            if (v.isNull()) {
                value = null;
            } else if (v.isNumber()) {
                value = v.asDouble();
            } else if (v.isBoolean()) {
                value = v.asBoolean();
            } else {
                value = v.asText();
            }
            map.put(entry.getKey(), value);
        });
        return map;
    }

    // ------------------------------------------------------------------ gate

    @Test
    @DisplayName("Java scoring matches Python within 1e-5 across the whole fixture")
    void scoresMatchPython() {
        assertThat(rows).hasSize(expectedScores.length);

        float[] flat = assembler.assembleBatch(rows);
        double[] actual = scorer.scoreBatch(flat, rows.size());

        double maxDiff = 0.0;
        int worstIndex = -1;
        for (int i = 0; i < actual.length; i++) {
            double diff = Math.abs(actual[i] - expectedScores[i]);
            if (diff > maxDiff) {
                maxDiff = diff;
                worstIndex = i;
            }
        }

        // Printed unconditionally: this number is evidence, and it belongs in the
        // README rather than only appearing when the gate fails.
        System.out.printf(
                "[parity] rows=%d  max|java-python|=%.3e  tolerance=%.0e  model=%s%n",
                actual.length, maxDiff, TOLERANCE, spec.modelVersion());

        assertThat(maxDiff)
                .as("max |java - python| over %d rows; worst was transaction %s "
                                + "(java=%s python=%s)",
                        actual.length,
                        worstIndex >= 0 ? transactionIds.get(worstIndex) : "n/a",
                        worstIndex >= 0 ? actual[worstIndex] : Double.NaN,
                        worstIndex >= 0 ? expectedScores[worstIndex] : Double.NaN)
                .isLessThan(TOLERANCE);
    }

    @Test
    @DisplayName("Ranking is preserved wherever scores differ meaningfully")
    void rankingIsPreserved() {
        float[] flat = assembler.assembleBatch(rows);
        double[] actual = scorer.scoreBatch(flat, rows.size());

        // Walk the Python ordering; the Java scores must not drop by more than
        // the tolerance anywhere along it.
        //
        // Exact rank equality is deliberately NOT asserted. ONNX Runtime returns
        // float32 while the Python model returns float64, so scores agreeing to
        // ~1e-7 can tie-break differently. Demanding identical ordering would be
        // asserting that two precisions round identically, which neither runtime
        // offers. What matters is that no inversion is large enough to move a
        // transaction across a decision band, and the bands sit orders of
        // magnitude further apart than this tolerance.
        Integer[] order = new Integer[actual.length];
        for (int i = 0; i < order.length; i++) {
            order[i] = i;
        }
        java.util.Arrays.sort(order, (a, b) -> Double.compare(expectedScores[a], expectedScores[b]));

        double worstInversion = 0.0;
        for (int i = 1; i < order.length; i++) {
            double drop = actual[order[i - 1]] - actual[order[i]];
            worstInversion = Math.max(worstInversion, drop);
        }
        assertThat(worstInversion)
                .as("largest ranking inversion against the Python ordering")
                .isLessThan(TOLERANCE);
    }

    @Test
    @DisplayName("Batched and per-record scoring agree exactly")
    void batchingDoesNotChangeScores() {
        // If these diverged, the measured latency and the measured decisions
        // would come from different systems.
        double[] batched = scorer.scoreBatch(assembler.assembleBatch(rows), rows.size());
        for (int i = 0; i < Math.min(200, rows.size()); i++) {
            double single = scorer.score(assembler.assemble(rows.get(i)));
            assertThat(single)
                    .as("row %d (%s)", i, transactionIds.get(i))
                    .isEqualTo(batched[i]);
        }
    }

    @Test
    @DisplayName("Assembled vectors are finite and the declared width")
    void assembledVectorsAreWellFormed() {
        for (int i = 0; i < Math.min(500, rows.size()); i++) {
            float[] v = assembler.assemble(rows.get(i));
            assertThat(v).hasSize(spec.featureCount());
            for (int j = 0; j < v.length; j++) {
                assertThat(Float.isFinite(v[j]))
                        .as("feature '%s' of row %s", spec.featureNames().get(j), transactionIds.get(i))
                        .isTrue();
            }
        }
    }

    @Test
    @DisplayName("Decisions derived from Java scores match those from Python scores")
    void decisionsAgree() {
        // The end-to-end consequence: parity only matters because these bands
        // drive ledger postings. A disagreement here IS a wrong posting.
        double[] actual = scorer.scoreBatch(assembler.assembleBatch(rows), rows.size());
        FeatureSpec.Thresholds t = spec.thresholds();

        int disagreements = 0;
        for (int i = 0; i < actual.length; i++) {
            if (!t.decide(actual[i]).equals(t.decide(expectedScores[i]))) {
                disagreements++;
            }
        }
        assertThat(disagreements)
                .as("transactions whose DECISION differs between Java and Python")
                .isZero();
    }

    @Test
    @DisplayName("Every score is a valid probability")
    void scoresAreProbabilities() {
        double[] actual = scorer.scoreBatch(assembler.assembleBatch(rows), rows.size());
        for (double s : actual) {
            assertThat(s).isBetween(0.0, 1.0);
        }
    }
}
