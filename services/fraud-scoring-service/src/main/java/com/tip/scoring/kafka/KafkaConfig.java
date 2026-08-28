package com.tip.scoring.kafka;

import com.tip.avro.RawTransaction;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.transaction.KafkaTransactionManager;
import org.springframework.util.backoff.FixedBackOff;
import org.springframework.kafka.listener.DefaultErrorHandler;

/**
 * Kafka wiring for the batch scoring listener.
 *
 * <p>The container is transactional: the consumer's offsets are committed as part of the same
 * Kafka transaction that produces the scored messages. Either the batch is scored and committed,
 * or neither happens and the records are redelivered — which is what makes this stage
 * exactly-once rather than at-least-once.
 */
@Configuration
public class KafkaConfig {

    /**
     * Batch listener container.
     *
     * <p>Concurrency should not exceed the input topic's partition count (6): extra consumers in a
     * group simply idle, holding memory and an ONNX session each for no throughput.
     */
    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, RawTransaction>
            batchListenerContainerFactory(
                    ConsumerFactory<String, RawTransaction> consumerFactory,
                    KafkaTransactionManager<String, Object> transactionManager,
                    KafkaProperties properties) {

        ConcurrentKafkaListenerContainerFactory<String, RawTransaction> factory =
                new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(consumerFactory);
        factory.setBatchListener(true);
        factory.setConcurrency(3);
        factory.getContainerProperties().setKafkaAwareTransactionManager(transactionManager);

        // Deserialization failures are not retryable -- replaying a malformed
        // message produces the same malformed message. Retrying would wedge the
        // partition, which is precisely the failure mode CE-05 tests for.
        // Two quick attempts cover a transient broker hiccup, then the record
        // goes to the error handler rather than blocking the partition forever.
        factory.setCommonErrorHandler(new DefaultErrorHandler(new FixedBackOff(500L, 2L)));

        return factory;
    }

    @Bean
    public ConsumerFactory<String, RawTransaction> rawTransactionConsumerFactory(
            KafkaProperties properties) {
        return new DefaultKafkaConsumerFactory<>(properties.buildConsumerProperties(null));
    }

    @Bean
    public KafkaTransactionManager<String, Object> kafkaTransactionManager(
            org.springframework.kafka.core.ProducerFactory<String, Object> producerFactory) {
        return new KafkaTransactionManager<>(producerFactory);
    }

    /** Exposed for the listener; the template inherits the transactional producer factory. */
    @Bean
    public KafkaTemplate<String, com.tip.avro.ScoredTransaction> scoredTransactionTemplate(
            org.springframework.kafka.core.ProducerFactory<String, com.tip.avro.ScoredTransaction>
                    producerFactory) {
        return new KafkaTemplate<>(producerFactory);
    }
}
