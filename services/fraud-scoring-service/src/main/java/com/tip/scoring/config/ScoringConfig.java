package com.tip.scoring.config;

import com.tip.scoring.features.FeatureAssembler;
import com.tip.scoring.onnx.OnnxScorer;
import com.tip.scoring.spec.FeatureSpec;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires the serving contract into the application.
 *
 * <p>Everything here fails at startup rather than at inference. A missing model, a spec that
 * disagrees with the graph, or synthetic artefacts in a real environment are all conditions where
 * the service should refuse to become ready — not conditions to discover one message at a time in
 * a consumer loop while the DLQ fills up.
 */
@Configuration
@EnableConfigurationProperties(ScoringProperties.class)
public class ScoringConfig {

    private static final Logger log = LoggerFactory.getLogger(ScoringConfig.class);

    @Bean
    public FeatureSpec featureSpec(ScoringProperties properties) {
        Path path = Path.of(properties.specPath());
        if (!Files.exists(path)) {
            throw new IllegalStateException(
                    "Feature spec not found at " + path.toAbsolutePath()
                            + ". It is mounted read-only from artifacts/model; check the volume.");
        }
        FeatureSpec spec = FeatureSpec.load(path);

        log.info("Loaded feature spec: model={} features={} dataset={} gitSha={}",
                spec.modelVersion(), spec.featureCount(), spec.dataset(), spec.gitSha());
        log.info("Decision bands: review>={} decline>={}",
                spec.thresholds().review(), spec.thresholds().decline());

        if (spec.isSynthetic() && !properties.allowSyntheticModel()) {
            throw new IllegalStateException(
                    "Refusing to start: these artefacts were trained on SYNTHETIC data ("
                            + spec.modelVersion() + "). Such a model scores plausibly and means "
                            + "nothing. Set tip.scoring.allow-synthetic-model=true if this is "
                            + "deliberate, e.g. an integration environment.");
        }
        if (spec.isSynthetic()) {
            log.warn("SYNTHETIC model in use ({}). Scores are meaningless; this is permitted only "
                    + "because tip.scoring.allow-synthetic-model=true.", spec.modelVersion());
        }
        return spec;
    }

    @Bean
    public FeatureAssembler featureAssembler(FeatureSpec spec) {
        return new FeatureAssembler(spec);
    }

    @Bean(destroyMethod = "close")
    public OnnxScorer onnxScorer(ScoringProperties properties, FeatureSpec spec,
                                 MeterRegistry registry) {
        Path model = Path.of(properties.modelPath());
        if (!Files.exists(model)) {
            throw new IllegalStateException(
                    "ONNX model not found at " + model.toAbsolutePath()
                            + ". It is mounted read-only from artifacts/model; check the volume.");
        }

        OnnxScorer scorer = new OnnxScorer(model, spec, properties.sessionPoolSize());
        log.info("ONNX model loaded in {} ms, {} sessions pooled",
                scorer.loadMillis(), scorer.poolSize());

        // PRD 5.8 budgets model load at under 3 seconds. Recorded rather than
        // asserted: a slow load on a cold volume is worth seeing on a dashboard,
        // not worth refusing to start over.
        Gauge.builder("tip_model_load_seconds", scorer, s -> s.loadMillis() / 1000.0)
                .description("Time to load the ONNX model at boot")
                .register(registry);

        Gauge.builder("tip_onnx_session_pool_size", scorer, OnnxScorer::poolSize)
                .description("Pooled ONNX sessions, sized to listener concurrency")
                .register(registry);

        return scorer;
    }
}
