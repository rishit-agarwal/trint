package com.tip.scoring.onnx;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import com.tip.scoring.spec.FeatureSpec;
import java.io.Closeable;
import java.nio.FloatBuffer;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * In-process fraud scoring via ONNX Runtime.
 *
 * <p>The model is loaded once at construction and held for the process lifetime; loading per
 * request would dominate the latency budget entirely.
 *
 * <p><b>On the session pool:</b> {@code OrtSession.run()} is documented as thread-safe, so a pool
 * is not required for correctness. It is here for throughput: concurrent calls into one session
 * contend on the internal tensor allocator, and under batch load that contention shows up directly
 * in p99. The pool is sized to the listener concurrency, so each consumer thread gets its own
 * session and never blocks on another.
 *
 * <p>The graph contains the <b>model only</b> — no preprocessing. Feature assembly happens in
 * {@code FeatureAssembler} from the same spec the model was trained against, which is what lets
 * the parity gate catch a feature-order bug instead of burying it inside an opaque blob.
 */
public final class OnnxScorer implements Closeable {

    private final OrtEnvironment environment;
    private final BlockingQueue<OrtSession> pool;
    private final OrtSession[] allSessions;
    private final FeatureSpec spec;
    private final int featureCount;
    private final long loadMillis;

    public OnnxScorer(Path modelPath, FeatureSpec spec, int poolSize) {
        if (poolSize < 1) {
            throw new IllegalArgumentException("poolSize must be >= 1, got " + poolSize);
        }
        this.spec = spec;
        this.featureCount = spec.featureCount();
        this.environment = OrtEnvironment.getEnvironment();
        this.pool = new ArrayBlockingQueue<>(poolSize);
        this.allSessions = new OrtSession[poolSize];

        long start = System.currentTimeMillis();
        try {
            for (int i = 0; i < poolSize; i++) {
                OrtSession.SessionOptions options = new OrtSession.SessionOptions();
                // One intra-op thread per session: the pool already provides
                // parallelism across records, and letting each session spawn its
                // own thread pool oversubscribes the CPU under batch load.
                options.setIntraOpNumThreads(1);
                options.setOptimizationLevel(
                        OrtSession.SessionOptions.OptLevel.ALL_OPT);
                OrtSession session = environment.createSession(modelPath.toString(), options);
                allSessions[i] = session;
                pool.add(session);
            }
        } catch (OrtException e) {
            close();
            throw new IllegalStateException("Failed to load ONNX model from " + modelPath, e);
        }
        this.loadMillis = System.currentTimeMillis() - start;

        verifyGraphMatchesSpec();
    }

    /**
     * Refuse to serve a model whose input width disagrees with the spec.
     *
     * <p>Checked at startup rather than on first request: the service reports readiness=false and
     * never receives traffic, instead of failing one message at a time in a consumer loop.
     */
    private void verifyGraphMatchesSpec() {
        OrtSession session = allSessions[0];
        try {
            var info = session.getInputInfo().get(spec.onnx().inputName());
            if (info == null) {
                throw new IllegalStateException(
                        "ONNX graph has no input named '" + spec.onnx().inputName()
                                + "'; graph inputs are " + session.getInputNames());
            }
            if (info.getInfo() instanceof ai.onnxruntime.TensorInfo tensorInfo) {
                long[] shape = tensorInfo.getShape();
                if (shape.length == 2 && shape[1] > 0 && shape[1] != featureCount) {
                    throw new IllegalStateException(
                            "ONNX input width " + shape[1] + " does not match the spec's "
                                    + featureCount + " features. The model and the feature spec "
                                    + "are from different training runs; scoring would be garbage.");
                }
            }
            if (!session.getOutputNames().contains(spec.onnx().probabilityOutputName())) {
                throw new IllegalStateException(
                        "ONNX graph has no output named '" + spec.onnx().probabilityOutputName()
                                + "'; outputs are " + session.getOutputNames());
            }
        } catch (OrtException e) {
            throw new IllegalStateException("Could not inspect the ONNX graph", e);
        }
    }

    /** Score one row. Prefer {@link #scoreBatch} in the consumer path. */
    public double score(float[] featureVector) {
        return scoreBatch(featureVector, 1)[0];
    }

    /**
     * Score a batch from a flat {@code [rows * nFeatures]} buffer.
     *
     * <p>One tensor per poll rather than one call per record: the per-call overhead is a
     * meaningful share of the total at these model sizes, which is why the listener assembles a
     * batch and this method exists.
     */
    public double[] scoreBatch(float[] flatFeatures, int rows) {
        if (rows <= 0) {
            return new double[0];
        }
        if (flatFeatures.length != (long) rows * featureCount) {
            throw new IllegalArgumentException(
                    "Expected " + ((long) rows * featureCount) + " values for " + rows
                            + " rows of " + featureCount + " features, got " + flatFeatures.length);
        }

        OrtSession session = borrow();
        try (OnnxTensor input = OnnxTensor.createTensor(
                environment, FloatBuffer.wrap(flatFeatures), new long[] {rows, featureCount})) {

            try (OrtSession.Result result =
                    session.run(Map.of(spec.onnx().inputName(), input))) {

                Object raw = result.get(spec.onnx().probabilityOutputName())
                        .orElseThrow(() -> new IllegalStateException(
                                "ONNX output '" + spec.onnx().probabilityOutputName()
                                        + "' absent from the result"))
                        .getValue();

                if (!(raw instanceof float[][] probabilities)) {
                    // A ZipMap-wrapped output arrives as a List<Map<...>> instead.
                    // That would silently change the serving path, so name it.
                    throw new IllegalStateException(
                            "Expected a dense [N,2] probability tensor but got "
                                    + raw.getClass().getName()
                                    + "; the model was likely exported with ZipMap enabled");
                }

                int positive = spec.onnx().positiveClassIndex();
                double[] scores = new double[rows];
                for (int i = 0; i < rows; i++) {
                    scores[i] = probabilities[i][positive];
                }
                return scores;
            }
        } catch (OrtException e) {
            throw new IllegalStateException("ONNX inference failed", e);
        } finally {
            pool.add(session);
        }
    }

    private OrtSession borrow() {
        try {
            OrtSession session = pool.poll(5, TimeUnit.SECONDS);
            if (session == null) {
                throw new IllegalStateException(
                        "No ONNX session available within 5s; the pool is exhausted, which means "
                                + "inference is slower than the listener is feeding it");
            }
            return session;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for an ONNX session", e);
        }
    }

    public long loadMillis() {
        return loadMillis;
    }

    public int poolSize() {
        return allSessions.length;
    }

    public String modelVersion() {
        return spec.modelVersion();
    }

    @Override
    public void close() {
        for (OrtSession session : allSessions) {
            if (session != null) {
                try {
                    session.close();
                } catch (OrtException | RuntimeException e) {
                    // Best effort on shutdown; nothing useful remains to be done.
                }
            }
        }
    }
}
