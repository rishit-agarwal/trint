package com.tip.scoring.kafka;

import com.tip.avro.RawTransaction;
import com.tip.avro.ScoredTransaction;
import com.tip.scoring.config.ScoringProperties;
import com.tip.scoring.service.ScoringService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.List;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

/**
 * Consumes {@code transactions.raw} in batches, scores them, produces {@code transactions.scored}.
 *
 * <p><b>Batched by design.</b> The listener takes a whole poll and assembles a single
 * {@code [batch, nFeatures]} tensor rather than calling inference once per record. Per-call
 * overhead is a meaningful share of total latency at this model size, and reporting both
 * per-record and per-batch figures is the concrete answer to "how would you optimise inference
 * throughput".
 *
 * <p>Send and consume run inside one Kafka transaction, so offsets commit only if the scored
 * messages were produced. That is genuine exactly-once for this consume→produce stage; the
 * downstream ledger consumer reads {@code read_committed} and therefore never sees the output of
 * an aborted batch.
 *
 * <p>The listener never filters. Every input record produces exactly one output record, including
 * when the model is unavailable — those come through as {@code DEGRADED}.
 */
@Component
public class TransactionListener {

    private static final Logger log = LoggerFactory.getLogger(TransactionListener.class);

    private final ScoringService scoringService;
    private final KafkaTemplate<String, ScoredTransaction> template;
    private final ScoringProperties properties;
    private final Counter consumed;
    private final Counter produced;

    public TransactionListener(ScoringService scoringService,
                               KafkaTemplate<String, ScoredTransaction> template,
                               ScoringProperties properties,
                               MeterRegistry registry) {
        this.scoringService = scoringService;
        this.template = template;
        this.properties = properties;
        this.consumed = Counter.builder("tip_scoring_consumed_total")
                .description("Raw transactions consumed")
                .register(registry);
        this.produced = Counter.builder("tip_scoring_produced_total")
                .description("Scored transactions produced")
                .register(registry);
    }

    @KafkaListener(
            topics = "${tip.scoring.input-topic:transactions.raw}",
            groupId = "${spring.kafka.consumer.group-id:fraud-scoring}",
            batch = "true",
            containerFactory = "batchListenerContainerFactory")
    public void onBatch(List<ConsumerRecord<String, RawTransaction>> records) {
        if (records.isEmpty()) {
            return;
        }

        List<RawTransaction> transactions = new ArrayList<>(records.size());
        for (ConsumerRecord<String, RawTransaction> record : records) {
            transactions.add(record.value());
        }
        consumed.increment(transactions.size());

        List<ScoredTransaction> scored = scoringService.scoreBatch(transactions);

        // The size contract, enforced rather than trusted. A short return here
        // would silently drop transactions -- the exact failure this pipeline is
        // built to make impossible.
        if (scored.size() != transactions.size()) {
            throw new IllegalStateException(
                    "Scoring returned " + scored.size() + " results for " + transactions.size()
                            + " transactions; refusing to commit a batch that would lose messages");
        }

        for (int i = 0; i < scored.size(); i++) {
            ScoredTransaction value = scored.get(i);
            // Keyed by accountRef so every event for one account stays on one
            // partition and preserves per-account order.
            template.send(properties.outputTopic(), value.getAccountRef(), value);
        }
        produced.increment(scored.size());

        if (log.isDebugEnabled()) {
            log.debug("Scored batch of {} from partition {}",
                    records.size(), records.get(0).partition());
        }
    }
}
