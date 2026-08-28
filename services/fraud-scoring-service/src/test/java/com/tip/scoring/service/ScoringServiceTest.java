package com.tip.scoring.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.tip.avro.Decision;
import com.tip.avro.RawTransaction;
import com.tip.avro.ScoredTransaction;
import com.tip.scoring.features.FeatureAssembler;
import com.tip.scoring.onnx.OnnxScorer;
import com.tip.scoring.spec.FeatureSpec;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

/**
 * Tests the scoring service's central promise: <b>a transaction is never dropped because the model
 * is unhealthy.</b>
 *
 * <p>A bank does not stop settling money because a risk model is slow. When inference fails, every
 * transaction in the batch must still be emitted — as DEGRADED, which the ledger posts to SUSPENSE.
 * Degraded settlement is a business decision someone can review later; a lost transaction is not
 * recoverable at all.
 */
@EnabledIf("artefactsPresent")
class ScoringServiceTest {

    private static FeatureSpec spec;
    private static FeatureAssembler assembler;
    private static OnnxScorer scorer;
    private static MeterRegistry registry;

    static Path artefactDir() {
        String configured = System.getProperty("tip.artifacts.dir");
        return configured != null ? Path.of(configured) : Path.of("../../artifacts/model");
    }

    @SuppressWarnings("unused") // referenced by @EnabledIf
    static boolean artefactsPresent() {
        Path dir = artefactDir();
        return Files.exists(dir.resolve("feature_spec.json"))
                && Files.exists(dir.resolve("model.onnx"));
    }

    @BeforeAll
    static void setUp() {
        spec = FeatureSpec.load(artefactDir().resolve("feature_spec.json"));
        assembler = new FeatureAssembler(spec);
        scorer = new OnnxScorer(artefactDir().resolve("model.onnx"), spec, 1);
        registry = new SimpleMeterRegistry();
    }

    @AfterAll
    static void tearDown() {
        if (scorer != null) {
            scorer.close();
        }
    }

    private static ScoringService service() {
        return new ScoringService(assembler, scorer, spec, registry);
    }

    /** A service whose inference always fails, standing in for an unhealthy model. */
    private static ScoringService failingService(RuntimeException cause) {
        return new ScoringService(assembler, scorer, spec, registry) {
            @Override
            protected double[] runInference(List<RawTransaction> transactions) {
                throw cause;
            }
        };
    }

    private static RawTransaction transaction(String id, double amount) {
        Map<String, String> card = new HashMap<>();
        card.put("ProductCD", "W");
        card.put("card4", "visa");
        card.put("card6", "debit");
        card.put("P_emaildomain", "gmail.com");

        Map<String, Double> numeric = new HashMap<>();
        numeric.put("TransactionAmt", amount);
        numeric.put("TransactionDT", 86_400.0 * 3);
        numeric.put("card1", 13926.0);

        return RawTransaction.newBuilder()
                .setTransactionId(id)
                .setAccountRef("acct-" + id)
                .setMerchantRef("merch-" + id)
                .setEventTimeMillis(Instant.ofEpochMilli(1_700_000_000_000L))
                .setAmountMinor(Math.round(amount * 100))
                .setCurrency("USD")
                .setProductCd("W")
                .setCardFeatures(card)
                .setEmailDomain("gmail.com")
                .setDeviceInfo(null)
                .setNumericFeatures(numeric)
                .setProducerSeq(1L)
                .setLabelIsFraud(null)
                .build();
    }

    private static List<RawTransaction> batch(int n) {
        List<RawTransaction> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            out.add(transaction("tx-" + i, 10.0 + i));
        }
        return out;
    }

    @Nested
    @DisplayName("Happy path")
    class HappyPath {

        @Test
        @DisplayName("returns exactly one result per input, in order")
        void oneResultPerInput() {
            // The size contract. A short return would silently drop transactions,
            // which is the failure this whole pipeline exists to prevent.
            List<RawTransaction> input = batch(25);
            List<ScoredTransaction> out = service().scoreBatch(input);

            assertThat(out).hasSameSizeAs(input);
            for (int i = 0; i < input.size(); i++) {
                assertThat(out.get(i).getTransactionId())
                        .isEqualTo(input.get(i).getTransactionId());
            }
        }

        @Test
        @DisplayName("assigns a real score and a non-degraded decision")
        void assignsScoreAndDecision() {
            ScoredTransaction s = service().scoreBatch(batch(1)).get(0);
            assertThat(s.getRiskScore()).isNotNull();
            assertThat(s.getRiskScore()).isBetween(0.0, 1.0);
            assertThat(s.getDecision()).isNotEqualTo(Decision.DEGRADED);
            assertThat(s.getModelVersion()).isEqualTo(spec.modelVersion());
        }

        @Test
        @DisplayName("the decision matches the spec's own band mapping")
        void decisionMatchesBands() {
            for (ScoredTransaction s : service().scoreBatch(batch(20))) {
                assertThat(s.getDecision().name())
                        .isEqualTo(spec.thresholds().decide(s.getRiskScore()));
            }
        }

        @Test
        @DisplayName("carries the transaction's identity and amount through unchanged")
        void carriesFieldsThrough() {
            RawTransaction in = transaction("tx-carry", 68.50);
            ScoredTransaction out = service().scoreBatch(List.of(in)).get(0);

            assertThat(out.getAccountRef()).isEqualTo(in.getAccountRef());
            assertThat(out.getMerchantRef()).isEqualTo(in.getMerchantRef());
            assertThat(out.getAmountMinor()).isEqualTo(in.getAmountMinor());
            assertThat(out.getProducerSeq()).isEqualTo(in.getProducerSeq());
            assertThat(out.getEventTimeMillis()).isEqualTo(in.getEventTimeMillis());
        }

        @Test
        @DisplayName("an empty batch is not an error")
        void emptyBatch() {
            assertThat(service().scoreBatch(List.of())).isEmpty();
        }

        @Test
        @DisplayName("records per-record scoring latency")
        void recordsLatency() {
            ScoredTransaction s = service().scoreBatch(batch(10)).get(0);
            assertThat(s.getScoringLatencyMicros()).isPositive();
        }
    }

    @Nested
    @DisplayName("Degraded path — the model is unhealthy")
    class DegradedPath {

        @Test
        @DisplayName("every transaction still comes out when inference fails")
        void neverDropsOnFailure() {
            // The single most important assertion in this file.
            List<RawTransaction> input = batch(50);
            List<ScoredTransaction> out =
                    failingService(new IllegalStateException("ONNX exploded")).scoreBatch(input);

            assertThat(out)
                    .as("no transaction may be lost because the model failed")
                    .hasSameSizeAs(input);
            for (int i = 0; i < input.size(); i++) {
                assertThat(out.get(i).getTransactionId())
                        .isEqualTo(input.get(i).getTransactionId());
            }
        }

        @Test
        @DisplayName("degraded transactions carry a null score, not a fabricated one")
        void nullScoreNotZero() {
            // Zero would read as "very low risk" and auto-approve. Null says
            // "unknown", and the ledger routes it to SUSPENSE for review.
            ScoredTransaction s = failingService(new IllegalStateException("boom"))
                    .scoreBatch(batch(1)).get(0);

            assertThat(s.getRiskScore()).isNull();
            assertThat(s.getDecision()).isEqualTo(Decision.DEGRADED);
        }

        @Test
        @DisplayName("degraded output names the model as unavailable")
        void modelVersionMarkedUnavailable() {
            ScoredTransaction s = failingService(new IllegalStateException("boom"))
                    .scoreBatch(batch(1)).get(0);
            assertThat(s.getModelVersion()).isEqualTo("unavailable");
        }

        @Test
        @DisplayName("a breaker-open rejection degrades rather than propagating")
        void breakerOpenDegrades() {
            // CallNotPermittedException cannot be constructed directly here, but
            // the handling is by type-agnostic catch, so any runtime failure
            // exercises the same path.
            List<ScoredTransaction> out = failingService(
                    new RuntimeException("CircuitBreaker 'onnxScoring' is OPEN"))
                    .scoreBatch(batch(5));

            assertThat(out).hasSize(5);
            assertThat(out).allMatch(s -> s.getDecision() == Decision.DEGRADED);
        }

        @Test
        @DisplayName("degradation is counted, so the dashboard shows it")
        void degradationIsCounted() {
            MeterRegistry local = new SimpleMeterRegistry();
            ScoringService svc = new ScoringService(assembler, scorer, spec, local) {
                @Override
                protected double[] runInference(List<RawTransaction> transactions) {
                    throw new IllegalStateException("boom");
                }
            };
            svc.scoreBatch(batch(3));

            double degraded = local.find("tip_degraded_total").counters()
                    .stream().mapToDouble(c -> c.count()).sum();
            assertThat(degraded).isPositive();

            double decisions = local.find("tip_decisions_total")
                    .tag("decision", "DEGRADED").counters()
                    .stream().mapToDouble(c -> c.count()).sum();
            assertThat(decisions).isEqualTo(3.0);
        }

        @Test
        @DisplayName("identity and amount survive degradation")
        void degradedStillCarriesTheTransaction() {
            // The ledger must be able to post this even without a score.
            RawTransaction in = transaction("tx-degraded", 42.00);
            ScoredTransaction out = failingService(new IllegalStateException("boom"))
                    .scoreBatch(List.of(in)).get(0);

            assertThat(out.getTransactionId()).isEqualTo("tx-degraded");
            assertThat(out.getAccountRef()).isEqualTo(in.getAccountRef());
            assertThat(out.getAmountMinor()).isEqualTo(4200L);
        }
    }

    @Nested
    @DisplayName("Metrics")
    class Metrics {

        @Test
        @DisplayName("records decision counts and stage timings")
        void recordsMetrics() {
            MeterRegistry local = new SimpleMeterRegistry();
            new ScoringService(assembler, scorer, spec, local).scoreBatch(batch(10));

            assertThat(local.find("tip_decisions_total").counters()).isNotEmpty();
            assertThat(local.find("tip_scoring_duration_seconds")
                    .tag("stage", "feature_assembly").timer()).isNotNull();
            assertThat(local.find("tip_scoring_duration_seconds")
                    .tag("stage", "inference").timer()).isNotNull();
            assertThat(local.find("tip_scoring_batch_size").summary()).isNotNull();
        }
    }
}
