package com.tip.replay.kafka;

import com.tip.avro.RawTransaction;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;

@Configuration
public class ProducerConfig {

    @Bean
    public KafkaTemplate<String, RawTransaction> rawTransactionTemplate(
            ProducerFactory<String, RawTransaction> producerFactory) {
        return new KafkaTemplate<>(producerFactory);
    }
}
