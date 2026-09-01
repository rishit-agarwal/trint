package com.tip.ledger.kafka;

import com.tip.avro.LedgerEvent;
import com.tip.avro.ScoredTransaction;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.ExponentialBackOff;

/**
 * Kafka wiring for the ledger consumer, including retry and dead-letter routing.
 *
 * <p>The retry policy is the interesting part. Three attempts with exponential backoff
 * (500 ms → 2 s → 8 s) covers a database that is briefly unavailable. Beyond that, retrying stops
 * helping and starts hurting: the partition stalls behind a message that is never going to
 * succeed.
 *
 * <p>Some failures should not be retried at all. A negative amount, a missing account reference,
 * or a record that failed to deserialise will fail identically on every attempt. Those are
 * classified as non-retryable and routed to the DLT immediately, so the partition keeps draining.
 * That property is what chaos experiment CE-05 asserts: inject a poison message and watch lag
 * continue to fall.
 */
@Configuration
public class LedgerKafkaConfig {

    private static final Logger log = LoggerFactory.getLogger(LedgerKafkaConfig.class);

    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, ScoredTransaction>
            ledgerListenerContainerFactory(
                    ConsumerFactory<String, ScoredTransaction> consumerFactory,
                    DefaultErrorHandler errorHandler) {

        ConcurrentKafkaListenerContainerFactory<String, ScoredTransaction> factory =
                new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(consumerFactory);
        // Manual ack, committed only after the database transaction. This is the
        // delivery guarantee; auto-commit would ack before the write and turn a
        // crash into lost money.
        factory.getContainerProperties().setAckMode(ContainerProperties.AckMode.MANUAL_IMMEDIATE);
        factory.setConcurrency(3);
        factory.setCommonErrorHandler(errorHandler);
        return factory;
    }

    /**
     * Routes exhausted retries and non-retryable failures to the DLT, with the reason in a header
     * so a post-mortem does not require guessing.
     */
    @Bean
    public DefaultErrorHandler ledgerErrorHandler(
            KafkaTemplate<String, ScoredTransaction> template,
            @Value("${tip.ledger.dlt-topic:transactions.scored.DLT}") String dltTopic,
            MeterRegistry registry) {

        Counter dltMessages = Counter.builder("tip_dlt_messages_total")
                .description("Messages routed to the dead letter topic").register(registry);
        Counter retryAttempts = Counter.builder("tip_retry_attempts_total")
                .description("Retry attempts before success or DLT").register(registry);

        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(
                template,
                (record, exception) -> {
                    dltMessages.increment();
                    log.error("Routing to DLT: topic={} partition={} offset={} reason={}",
                            record.topic(), record.partition(), record.offset(),
                            exception.getMessage());
                    // DLT keeps 3 partitions, so send to partition 0 rather than
                    // preserving the source partition index, which may not exist.
                    return new TopicPartition(dltTopic, 0);
                });

        // 3 attempts: 500ms -> 2s -> 8s. (Spring 6.2 folded the old
        // ExponentialBackOffWithMaxRetries into ExponentialBackOff.setMaxAttempts.)
        ExponentialBackOff backOff = new ExponentialBackOff();
        backOff.setInitialInterval(500L);
        backOff.setMultiplier(4.0);
        backOff.setMaxInterval(8_000L);
        backOff.setMaxAttempts(3);

        DefaultErrorHandler handler = new DefaultErrorHandler(recoverer, backOff);

        // Straight to the DLT, no retries. Replaying these produces the identical
        // failure and stalls the partition behind them.
        handler.addNotRetryableExceptions(
                NonRetryableLedgerException.class,
                org.springframework.kafka.support.serializer.DeserializationException.class,
                org.apache.avro.AvroRuntimeException.class,
                org.springframework.dao.DataIntegrityViolationException.class);

        handler.setRetryListeners((record, ex, deliveryAttempt) -> {
            retryAttempts.increment();
            log.warn("Retry {} for offset {} on {}: {}",
                    deliveryAttempt, record.offset(), record.topic(), ex.getMessage());
        });

        return handler;
    }

    /** Template used by the outbox relay to publish ledger events. */
    @Bean
    public KafkaTemplate<String, LedgerEvent> ledgerEventTemplate(
            org.springframework.kafka.core.ProducerFactory<String, LedgerEvent> producerFactory) {
        return new KafkaTemplate<>(producerFactory);
    }

    /**
     * Template used by the dead-letter recoverer to republish the failed record.
     *
     * <p>Separate from {@link #ledgerEventTemplate} because the value types differ and Spring
     * resolves {@code KafkaTemplate} injection points by their generic parameters: the outbox
     * publishes {@code LedgerEvent}, while the DLT carries the {@code ScoredTransaction} that
     * could not be posted. A single template cannot satisfy both, and the missing one is not a
     * compile error — it surfaces only at context refresh, when the container fails to start.
     */
    @Bean
    public KafkaTemplate<String, ScoredTransaction> scoredTransactionTemplate(
            org.springframework.kafka.core.ProducerFactory<String, ScoredTransaction>
                    producerFactory) {
        return new KafkaTemplate<>(producerFactory);
    }
}
