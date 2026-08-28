package com.tip.replay.service;

import com.tip.avro.RawTransaction;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

/**
 * Publishes transactions to {@code transactions.raw}.
 *
 * <p>The producer is configured for idempotence ({@code enable.idempotence=true},
 * {@code acks=all}), which is what chaos experiment CE-08 exercises: induce 30% packet loss,
 * observe the producer retry, and verify that zero duplicates land downstream. Retries without
 * idempotence would produce exactly those duplicates.
 *
 * <p>Messages are keyed by {@code accountRef} so every event for one account lands on one
 * partition and preserves order. {@code producerSeq} is monotonic per key, which lets the
 * duplicate-injection test assert exactly-once downstream by comparing distinct sequence numbers
 * produced against journal entries committed.
 */
@Service
public class TransactionPublisher {

    private static final Logger log = LoggerFactory.getLogger(TransactionPublisher.class);

    private final KafkaTemplate<String, RawTransaction> template;
    private final String topic;
    private final MeterRegistry registry;

    private final Counter produced;
    private final Counter produceErrors;
    private final Counter injectedDuplicates;
    private final Timer produceTimer;

    /** Monotonic per partition key. */
    private final Map<String, AtomicLong> sequences = new ConcurrentHashMap<>();

    /**
     * Fraction of messages deliberately sent twice, for the duplicate-injection test. At 0.05 the
     * ledger should show journal entries equal to the count of DISTINCT transaction ids, and
     * suppressed duplicates at roughly 5% of the total.
     */
    private final AtomicReference<Double> duplicateRatio = new AtomicReference<>(0.0);

    private final AtomicLong totalProduced = new AtomicLong();

    public TransactionPublisher(KafkaTemplate<String, RawTransaction> template,
                                @Value("${tip.replay.raw-topic:transactions.raw}") String topic,
                                MeterRegistry registry) {
        this.template = template;
        this.topic = topic;
        this.registry = registry;
        this.produced = Counter.builder("tip_produced_total").tag("topic", topic)
                .description("Transactions published").register(registry);
        this.produceErrors = Counter.builder("tip_produce_errors_total").tag("topic", topic)
                .description("Publish failures").register(registry);
        this.injectedDuplicates = Counter.builder("tip_injected_duplicates_total")
                .description("Deliberate duplicates emitted for the idempotency test")
                .register(registry);
        this.produceTimer = Timer.builder("tip_produce_duration_seconds").tag("topic", topic)
                .description("Time to publish one transaction")
                .publishPercentileHistogram().register(registry);

        Gauge.builder("tip_duplicate_ratio", duplicateRatio, AtomicReference::get)
                .description("Configured duplicate-injection ratio").register(registry);
    }

    /** Publish one transaction, honouring the configured duplicate-injection ratio. */
    public void publish(RawTransaction tx) {
        long start = System.nanoTime();
        try {
            template.send(topic, tx.getAccountRef(), tx).join();
            produced.increment();
            totalProduced.incrementAndGet();

            double ratio = duplicateRatio.get();
            if (ratio > 0 && ThreadLocalRandom.current().nextDouble() < ratio) {
                // Byte-identical resend, same transactionId. The ledger must
                // commit exactly one journal entry for the pair.
                template.send(topic, tx.getAccountRef(), tx).join();
                injectedDuplicates.increment();
                produced.increment();
            }
        } catch (Exception e) {
            produceErrors.increment();
            log.error("Failed to publish {}", tx.getTransactionId(), e);
            throw e;
        } finally {
            produceTimer.record(System.nanoTime() - start, java.util.concurrent.TimeUnit.NANOSECONDS);
        }
    }

    /**
     * Build a transaction from loosely-typed source fields.
     *
     * <p>Account and merchant references are derived here rather than carried in the payload,
     * because IEEE-CIS has no account concept — see {@code docs/database.md}.
     */
    public RawTransaction build(String transactionId, Map<String, Object> fields) {
        Map<String, String> card = new HashMap<>();
        Map<String, Double> numeric = new HashMap<>();

        fields.forEach((key, value) -> {
            if (value == null) {
                return;
            }
            if (value instanceof Number n) {
                numeric.put(key, n.doubleValue());
            } else {
                String text = value.toString();
                if (!text.isBlank()) {
                    card.put(key, text);
                }
            }
        });

        String accountRef = derive(
                str(fields.get("card1")), str(fields.get("card2")), str(fields.get("addr1")));
        String merchantRef = derive(
                str(fields.get("ProductCD")), str(fields.get("R_emaildomain")));

        long amountMinor = Math.round(toDouble(fields.get("TransactionAmt"), 0.0) * 100);
        if (amountMinor <= 0) {
            // The ledger rejects non-positive amounts as non-retryable. Producing
            // one deliberately is how CE-05 injects a poison message; producing
            // one accidentally would just fill the DLT, so clamp by default.
            amountMinor = 1;
        }

        String key = accountRef;
        long seq = sequences.computeIfAbsent(key, k -> new AtomicLong()).incrementAndGet();

        return RawTransaction.newBuilder()
                .setTransactionId(transactionId)
                .setAccountRef(accountRef)
                .setMerchantRef(merchantRef)
                .setEventTimeMillis(Instant.now())
                .setAmountMinor(amountMinor)
                .setCurrency("USD")
                .setProductCd(str(fields.get("ProductCD")))
                .setCardFeatures(card)
                .setEmailDomain(str(fields.get("P_emaildomain")))
                .setDeviceInfo(str(fields.get("DeviceInfo")))
                .setNumericFeatures(numeric)
                .setProducerSeq(seq)
                // Carried for offline evaluation only. The scoring service does
                // not read it and does not propagate it.
                .setLabelIsFraud(fields.get("isFraud") instanceof Number n ? n.intValue() : null)
                .build();
    }

    /** Stable 16-char pseudo-reference. The dataset has no account identifiers. */
    static String derive(String... parts) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String part : parts) {
                digest.update((part == null ? "" : part).getBytes(StandardCharsets.UTF_8));
                digest.update((byte) '|');
            }
            StringBuilder hex = new StringBuilder();
            byte[] bytes = digest.digest();
            for (int i = 0; i < 8; i++) {
                hex.append(String.format("%02x", bytes[i]));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String str(Object value) {
        return value == null ? null : value.toString();
    }

    private static double toDouble(Object value, double fallback) {
        if (value instanceof Number n) {
            return n.doubleValue();
        }
        if (value != null) {
            try {
                return Double.parseDouble(value.toString());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    public void setDuplicateRatio(double ratio) {
        if (ratio < 0 || ratio > 1) {
            throw new IllegalArgumentException("duplicate ratio must be in [0,1], got " + ratio);
        }
        duplicateRatio.set(ratio);
        log.warn("Duplicate injection ratio set to {}", ratio);
    }

    public double duplicateRatio() {
        return duplicateRatio.get();
    }

    public long totalProduced() {
        return totalProduced.get();
    }

    public MeterRegistry registry() {
        return registry;
    }
}
