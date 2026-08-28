package com.tip.scoring.spec;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The Python→Java serving contract, loaded from {@code feature_spec.json}.
 *
 * <p><b>Feature order comes from this file and nowhere else.</b> It is never hardcoded in Java.
 * That is not a stylistic preference: a silent column reorder produces a model that runs fine,
 * returns plausible probabilities, and scores garbage — with no exception, no log line, and no
 * failing health check. It is the single highest-risk defect in this project, and reading the
 * order from the same artefact the model was trained against is what removes it.
 *
 * <p>The spec also carries the ONNX input/output names and the positive-class column index, so
 * those are looked up rather than assumed. Converter versions change them.
 */
public final class FeatureSpec {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final int specVersion;
    private final String modelVersion;
    private final String gitSha;
    private final String dataset;
    private final boolean synthetic;
    private final double missingFill;
    private final String nullKey;
    private final List<FeatureDef> features;
    private final Map<String, Map<String, Double>> encoders;
    private final Thresholds thresholds;
    private final OnnxIo onnx;

    private FeatureSpec(int specVersion, String modelVersion, String gitSha, String dataset,
                        boolean synthetic, double missingFill, String nullKey,
                        List<FeatureDef> features, Map<String, Map<String, Double>> encoders,
                        Thresholds thresholds, OnnxIo onnx) {
        this.specVersion = specVersion;
        this.modelVersion = modelVersion;
        this.gitSha = gitSha;
        this.dataset = dataset;
        this.synthetic = synthetic;
        this.missingFill = missingFill;
        this.nullKey = nullKey;
        this.features = List.copyOf(features);
        this.encoders = Collections.unmodifiableMap(encoders);
        this.thresholds = thresholds;
        this.onnx = onnx;
    }

    /** ONNX graph input/output names, read from the spec rather than assumed. */
    public record OnnxIo(String inputName, String probabilityOutputName, int positiveClassIndex,
                         int opset) {}

    /**
     * Decision bands. {@code review <= decline} is enforced at load: if they invert, the REVIEW
     * band is empty and the three-way decision silently collapses to two.
     */
    public record Thresholds(double review, double decline) {
        public Thresholds {
            if (review > decline) {
                throw new IllegalArgumentException(
                        "t_review (" + review + ") must not exceed t_decline (" + decline
                                + "); an inverted band makes REVIEW unreachable");
            }
        }

        /** Mirrors {@code tip_ml.threshold.decide}. Lower bound inclusive at each edge. */
        public String decide(double score) {
            if (score >= decline) {
                return "DECLINE";
            }
            if (score >= review) {
                return "REVIEW";
            }
            return "APPROVE";
        }
    }

    /** One feature, in tensor-column order. */
    public record FeatureDef(String name, FeatureOp op, String source, List<String> sources,
                             String sourceType, String encoder, String category, double fill,
                             Double unseen, Double divisor, Double period) {

        public boolean isNumericSource() {
            return "numeric".equals(sourceType);
        }
    }

    // ------------------------------------------------------------------ load

    public static FeatureSpec load(Path path) {
        try (InputStream in = Files.newInputStream(path)) {
            return parse(MAPPER.readTree(in));
        } catch (IOException e) {
            throw new IllegalStateException("Could not read feature spec at " + path, e);
        }
    }

    public static FeatureSpec parse(JsonNode root) {
        List<FeatureDef> features = new ArrayList<>();
        for (JsonNode f : root.path("features")) {
            List<String> sources = new ArrayList<>();
            if (f.hasNonNull("sources")) {
                f.get("sources").forEach(s -> sources.add(s.asText()));
            }
            features.add(new FeatureDef(
                    f.path("name").asText(),
                    FeatureOp.valueOf(f.path("op").asText()),
                    f.hasNonNull("source") ? f.get("source").asText() : null,
                    List.copyOf(sources),
                    f.hasNonNull("source_type") ? f.get("source_type").asText() : "string",
                    f.hasNonNull("encoder") ? f.get("encoder").asText() : null,
                    f.hasNonNull("category") ? f.get("category").asText() : null,
                    f.path("fill").asDouble(),
                    f.hasNonNull("unseen") ? f.get("unseen").asDouble() : null,
                    f.hasNonNull("divisor") ? f.get("divisor").asDouble() : null,
                    f.hasNonNull("period") ? f.get("period").asDouble() : null));
        }

        Map<String, Map<String, Double>> encoders = new LinkedHashMap<>();
        JsonNode encoderNode = root.path("encoders");
        encoderNode.fieldNames().forEachRemaining(name -> {
            Map<String, Double> table = new LinkedHashMap<>();
            JsonNode entries = encoderNode.get(name);
            entries.fieldNames().forEachRemaining(k -> table.put(k, entries.get(k).asDouble()));
            encoders.put(name, Collections.unmodifiableMap(table));
        });

        JsonNode t = root.path("thresholds");
        Thresholds thresholds = new Thresholds(
                t.path("review").asDouble(), t.path("decline").asDouble());

        JsonNode o = root.path("onnx");
        OnnxIo onnx = new OnnxIo(
                o.path("inputName").asText("input"),
                o.path("probabilityOutputName").asText("probabilities"),
                o.path("positiveClassIndex").asInt(1),
                o.path("opset").asInt(15));

        FeatureSpec spec = new FeatureSpec(
                root.path("specVersion").asInt(1),
                root.path("modelVersion").asText("unknown"),
                root.path("gitSha").asText("unknown"),
                root.path("dataset").asText("unknown"),
                root.path("synthetic").asBoolean(false),
                root.path("missingFill").asDouble(-1.0),
                root.path("nullKey").asText("__NULL__"),
                features, encoders, thresholds, onnx);

        spec.validate(root.path("nFeatures").asInt(features.size()));
        return spec;
    }

    /**
     * Fail loudly at load rather than subtly at inference.
     *
     * <p>Every check here corresponds to a way the spec and the model could disagree while both
     * still appearing to work.
     */
    private void validate(int declaredCount) {
        if (features.isEmpty()) {
            throw new IllegalStateException("Feature spec declares no features");
        }
        if (declaredCount != features.size()) {
            throw new IllegalStateException(
                    "nFeatures=" + declaredCount + " but " + features.size() + " features listed");
        }
        for (FeatureDef f : features) {
            if (f.encoder() != null && !encoders.containsKey(f.encoder())) {
                throw new IllegalStateException(
                        "Feature '" + f.name() + "' references unknown encoder '" + f.encoder() + "'");
            }
            if (f.op().requiresSource() && f.source() == null) {
                throw new IllegalStateException("Feature '" + f.name() + "' has no source column");
            }
            if (f.op().requiresSources() && f.sources().isEmpty()) {
                throw new IllegalStateException("Feature '" + f.name() + "' has no source columns");
            }
        }
        long distinct = features.stream().map(FeatureDef::name).distinct().count();
        if (distinct != features.size()) {
            throw new IllegalStateException("Duplicate feature names in spec");
        }
    }

    // --------------------------------------------------------------- getters

    public int featureCount() {
        return features.size();
    }

    public List<FeatureDef> features() {
        return features;
    }

    public List<String> featureNames() {
        return features.stream().map(FeatureDef::name).toList();
    }

    public Map<String, Double> encoder(String name) {
        Map<String, Double> table = encoders.get(name);
        if (table == null) {
            throw new IllegalArgumentException("No encoder named " + name);
        }
        return table;
    }

    public double missingFill() {
        return missingFill;
    }

    public String nullKey() {
        return nullKey;
    }

    public Thresholds thresholds() {
        return thresholds;
    }

    public OnnxIo onnx() {
        return onnx;
    }

    public String modelVersion() {
        return modelVersion;
    }

    public String gitSha() {
        return gitSha;
    }

    public String dataset() {
        return dataset;
    }

    /** True when the artefacts came from generated data; such scores must never be trusted. */
    public boolean isSynthetic() {
        return synthetic;
    }

    public int specVersion() {
        return specVersion;
    }
}
