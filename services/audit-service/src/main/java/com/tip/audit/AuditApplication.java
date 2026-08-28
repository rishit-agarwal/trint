package com.tip.audit;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.kafka.annotation.EnableKafka;

/**
 * Append-only audit trail and reconciliation.
 *
 * <p>Consumes {@code ledger.events} and {@code transactions.scored.DLT}, writing both to an
 * append-only log. The service runs as a database role with no UPDATE, DELETE or TRUNCATE grant on
 * {@code audit_log}, so "append-only" is a property the database enforces rather than a promise
 * this code makes.
 *
 * <p>Outbox delivery is at-least-once, so the same event will arrive more than once. Dedupe is on
 * {@code (topic, partition, offset)} — that triple uniquely identifies a Kafka record, so a
 * redelivery is recognised without inspecting or trusting the payload.
 */
@SpringBootApplication
@EnableKafka
public class AuditApplication {

    public static void main(String[] args) {
        if (System.getProperty("org.apache.avro.SERIALIZABLE_PACKAGES") == null) {
            System.setProperty("org.apache.avro.SERIALIZABLE_PACKAGES", "com.tip.avro");
        }
        SpringApplication.run(AuditApplication.class, args);
    }
}
