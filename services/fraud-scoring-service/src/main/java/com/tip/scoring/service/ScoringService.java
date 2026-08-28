package com.tip.scoring.service;

import com.tip.avro.Decision;
import com.tip.avro.RawTransaction;
import com.tip.avro.ScoredTransaction;
import com.tip.scoring.features.FeatureAssembler;
import com.tip.scoring.features.FeatureAssembler.SourceRow;
import com.tip.scoring.onnx.OnnxScorer;
import com.tip.scoring.spec.FeatureSpec;
import io.github.resilience4j.bulkhead.annotation.Bulkhead;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Scores a batch of transactions and maps each score to a decision.
 *
 * <p><b>The pipeline must never drop a transaction because the model is unhealthy.</b> A bank does
 * not stop settling money because a risk model is slow. When inference fails or the circuit breaker
 * is open, every transaction in the batch is still emitted — with {@code score=null} and
 * {@code decision=DEGRADED}, which the ledger posts to SUSPENSE. Degraded settlement is a business
 * decision someone can review; a lost transaction is not recoverable.
 *
 * <p>The breaker exists to stop a slow model from consuming the whole latency budget, not to shed
 * load. The bulkhead caps concurrent inference so a spike cannot exhaust the JVM.
 */
@Service
public class ScoringService {

    private static final Logger log = LoggerFactory.getLogger(ScoringService.class);

    private final FeatureAssembler assembler;
    private final OnnxScorer scorer;
    private final FeatureSpec spec;

    private final Timer featureAssemblyTimer;
    private final Timer inferenceTimer;
    private final Timer totalTimer;
    private final MeterRegistry registry;

    public ScoringService(FeatureAssembler assembler, OnnxScorer scorer, FeatureSpec spec,
                          MeterRegistry registry) {
        this.assembler = assembler;
        this.scorer = scorer;
        this.spec = spec;
        this.registry = registry;

        this.featureAssemblyTimer = Timer.builder("tip_scoring_duration_seconds")
                .tag("stage", "feature_assembly")
                .description("Time to assemble the feature tensor for a batch")
                .publishPercentileHistogram()
                .register(registry);
        this.inferenceTimer = Timer.builder("tip_scoring_duration_seconds")
                .tag("stage", "inference")
                .description("Time inside ONNX Runtime for a batch")
                .publishPercentileHistogram()
                .register(registry);
        this.totalTimer = Timer.builder("tip_scoring_duration_seconds")
                .tag("stage", "total")
                .description("End-to-end scoring time for a batch")
                .publishPercentileHistogram()
                .register(registry);
    }

    /**
     * Score a batch. Always returns exactly one result per input, in order.
     *
     * <p>The return size is part of the contract: the caller emits one scored message per raw
     * message, and a short return would silently drop transactions.
     */
    public List<ScoredTransaction> scoreBatch(List<RawTransaction> transactions) {
        if (transactions.isEmpty()) {
            return List.of();
        }

        long batchStart = System.nanoTime();
        registry.summary("tip_scoring_batch_size").record(transactions.size());

        double[] scores;
        boolean degraded = false;
        try {
            scores = runInference(transactions);
        } catch (Exception e) {
            // Includes CallNotPermittedException when the breaker is open, and
            // BulkheadFullException under spike load. Both mean "score is
            // unavailable right now", not "discard this transaction".
            degraded = true;
            scores = null;
            countDegraded(e);
            log.warn("Scoring unavailable for a batch of {}; emitting DEGRADED. Cause: {}: {}",
                    transactions.size(), e.getClass().getSimpleName(), e.getMessage());
        }

        long perRecordNanos = (System.nanoTime() - batchStart) / transactions.size();
        List<ScoredTransaction> out = new ArrayList<>(transactions.size());
        for (int i = 0; i < transactions.size(); i++) {
            Double score = degraded ? null : scores[i];
            out.add(toScored(transactions.get(i), score, perRecordNanos / 1_000));
        }

        totalTimer.record(System.nanoTime() - batchStart, TimeUnit.NANOSECONDS);
        return out;
    }

    /**
     * The guarded call. A failure here becomes DEGRADED rather than propagating.
     *
     * <p>Annotated rather than wrapped by hand so the breaker's state and call counts are exported
     * by the Resilience4j Micrometer binding without extra plumbing.
     */
    @CircuitBreaker(name = "onnxScoring")
    @Bulkhead(name = "onnxScoring")
    protected double[] runInference(List<RawTransaction> transactions) {
        long assemblyStart = System.nanoTime();
        List<SourceRow> rows = new ArrayList<>(transactions.size());
        for (RawTransaction tx : transactions) {
            rows.add(AvroSourceRow.of(tx));
        }
        float[] flat = assembler.assembleBatch(rows);
        featureAssemblyTimer.record(System.nanoTime() - assemblyStart, TimeUnit.NANOSECONDS);

        long inferenceStart = System.nanoTime();
        double[] scores = scorer.scoreBatch(flat, transactions.size());
        inferenceTimer.record(System.nanoTime() - inferenceStart, TimeUnit.NANOSECONDS);

        return scores;
    }

    private void countDegraded(Exception cause) {
        Counter.builder("tip_degraded_total")
                .tag("reason", cause.getClass().getSimpleName())
                .description("Transactions emitted as DEGRADED because scoring was unavailable")
                .register(registry)
                .increment();
    }

    private ScoredTransaction toScored(RawTransaction tx, Double score, long latencyMicros) {
        Decision decision;
        if (score == null) {
            decision = Decision.DEGRADED;
        } else {
            decision = Decision.valueOf(spec.thresholds().decide(score));
            registry.summary("tip_risk_score").record(score);
        }

        Counter.builder("tip_decisions_total")
                .tag("decision", decision.name())
                .description("Decisions by type")
                .register(registry)
                .increment();

        return ScoredTransaction.newBuilder()
                .setTransactionId(tx.getTransactionId())
                .setAccountRef(tx.getAccountRef())
                .setMerchantRef(tx.getMerchantRef())
                .setEventTimeMillis(tx.getEventTimeMillis())
                .setAmountMinor(tx.getAmountMinor())
                .setCurrency(tx.getCurrency())
                .setProductCd(tx.getProductCd())
                .setCardFeatures(tx.getCardFeatures())
                .setEmailDomain(tx.getEmailDomain())
                .setDeviceInfo(tx.getDeviceInfo())
                .setNumericFeatures(tx.getNumericFeatures())
                .setProducerSeq(tx.getProducerSeq())
                // labelIsFraud is deliberately NOT propagated -- left null.
                //
                // ArchitectureTest rejected an earlier version that copied it
                // through, and the rule was right. Merely touching the accessor
                // puts the scoring path one character away from using ground
                // truth, and a model that reads the answer produces spectacular
                // offline metrics while nothing fails. The safest guarantee is
                // that the label never enters this service at all.
                //
                // Offline evaluation does not need it here: it joins predictions
                // back to ground truth on transactionId against the held-out
                // split, which is already on disk. Nothing is lost by dropping it
                // from the wire, and the guarantee becomes structural rather than
                // a matter of discipline.
                .setRiskScore(score)
                .setDecision(decision)
                .setModelVersion(score == null ? "unavailable" : spec.modelVersion())
                .setScoringLatencyMicros(latencyMicros)
                .setScoredAtMillis(Instant.now())
                .build();
    }
}
