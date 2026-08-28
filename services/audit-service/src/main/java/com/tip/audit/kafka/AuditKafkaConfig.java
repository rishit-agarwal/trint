package com.tip.audit.kafka;

import com.tip.avro.LedgerEvent;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.listener.ContainerProperties;

/**
 * Two listener factories, because the two topics carry different things.
 *
 * <p>Ledger events are well-formed Avro. The dead-letter topic, by contrast, may contain records
 * that failed to deserialise in the first place -- that is often precisely why they are there. A
 * strict Avro deserialiser on the DLT would fail on exactly the messages it exists to capture, so
 * that listener reads defensively.
 */
@Configuration
public class AuditKafkaConfig {

    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, LedgerEvent>
            auditListenerContainerFactory(KafkaProperties properties) {
        var factory = new ConcurrentKafkaListenerContainerFactory<String, LedgerEvent>();
        factory.setConsumerFactory(
                new DefaultKafkaConsumerFactory<>(properties.buildConsumerProperties(null)));
        // Acked only after the audit row commits.
        factory.getContainerProperties().setAckMode(ContainerProperties.AckMode.MANUAL_IMMEDIATE);
        factory.setConcurrency(2);
        return factory;
    }

    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, Object>
            deadLetterListenerContainerFactory(KafkaProperties properties) {
        var props = properties.buildConsumerProperties(null);
        // ErrorHandlingDeserializer wraps the Avro deserialiser so a malformed
        // payload surfaces as a null value rather than killing the listener. The
        // DLT is where malformed messages live; refusing to read them would make
        // the audit trail silent about the failures that matter most.
        props.put("value.deserializer",
                "org.springframework.kafka.support.serializer.ErrorHandlingDeserializer");
        props.put("spring.deserializer.value.delegate.class",
                "io.confluent.kafka.serializers.KafkaAvroDeserializer");

        var factory = new ConcurrentKafkaListenerContainerFactory<String, Object>();
        factory.setConsumerFactory(new DefaultKafkaConsumerFactory<>(props));
        factory.getContainerProperties().setAckMode(ContainerProperties.AckMode.MANUAL_IMMEDIATE);
        factory.setConcurrency(1);
        return factory;
    }
}
