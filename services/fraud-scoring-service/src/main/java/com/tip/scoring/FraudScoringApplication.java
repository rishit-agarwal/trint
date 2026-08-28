package com.tip.scoring;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.kafka.annotation.EnableKafka;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Consumes {@code transactions.raw}, scores in-process via ONNX Runtime, produces
 * {@code transactions.scored}.
 *
 * <p>This service is a consume→produce stage, so it gets genuine Kafka exactly-once semantics: a
 * transactional producer, with the downstream consumer reading {@code read_committed}. That is the
 * correct tool here because both the input and the output live in Kafka.
 *
 * <p>(The ledger, by contrast, produces nothing on its happy path — its output is a database write
 * — so it uses the transactional outbox instead. EOS covers consume→produce inside the cluster;
 * the outbox covers the DB→Kafka boundary EOS cannot reach. Different failure domains, different
 * mechanisms.)
 */
@SpringBootApplication
@EnableKafka
@EnableScheduling
public class FraudScoringApplication {

    public static void main(String[] args) {
        // Avro 1.12 added a class-security validator: SpecificDatumReader refuses
        // to deserialise into a class whose package is not explicitly trusted, and
        // KafkaAvroDeserializer with specific.avro.reader=true hits the same check.
        // Without this the service crash-loops on the first message with an
        // exception that names security rather than configuration.
        //
        // Set here as well as in the container's JVM flags, so running the jar
        // directly during development behaves the same as running the image.
        String trusted = System.getProperty("org.apache.avro.SERIALIZABLE_PACKAGES");
        if (trusted == null || trusted.isBlank()) {
            System.setProperty("org.apache.avro.SERIALIZABLE_PACKAGES", "com.tip.avro");
        }

        SpringApplication.run(FraudScoringApplication.class, args);
    }
}
