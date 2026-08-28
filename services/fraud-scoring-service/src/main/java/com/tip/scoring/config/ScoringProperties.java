package com.tip.scoring.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Scoring configuration.
 *
 * @param modelPath path to {@code model.onnx}; mounted read-only rather than baked into the image,
 *     so swapping a model version is a volume change and a restart, not a rebuild
 * @param specPath path to {@code feature_spec.json}, the Python→Java contract
 * @param sessionPoolSize ONNX sessions to hold. Sized to the listener concurrency so each consumer
 *     thread gets its own and never contends on the tensor allocator
 * @param outputTopic where scored transactions go
 * @param allowSyntheticModel refuse to start on synthetic artefacts unless explicitly permitted;
 *     a synthetic model scores plausibly and means nothing, which is exactly the sort of thing
 *     that reaches an environment nobody intended
 */
@ConfigurationProperties(prefix = "tip.scoring")
public record ScoringProperties(
        String modelPath,
        String specPath,
        int sessionPoolSize,
        String outputTopic,
        boolean allowSyntheticModel) {

    public ScoringProperties {
        if (modelPath == null || modelPath.isBlank()) {
            modelPath = "/models/model.onnx";
        }
        if (specPath == null || specPath.isBlank()) {
            specPath = "/models/feature_spec.json";
        }
        if (sessionPoolSize <= 0) {
            sessionPoolSize = 3;
        }
        if (outputTopic == null || outputTopic.isBlank()) {
            outputTopic = "transactions.scored";
        }
    }
}
