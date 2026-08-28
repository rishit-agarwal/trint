package com.tip.ledger;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.kafka.annotation.EnableKafka;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * The correctness centre of gravity.
 *
 * <p>Consumes {@code transactions.scored}, writes a balanced double-entry journal entry to
 * Postgres, and — in the <b>same database transaction</b> — writes an outbox row. A separate relay
 * publishes that row to {@code ledger.events}.
 *
 * <p>This service deliberately does <b>not</b> use Kafka exactly-once semantics. Its output on the
 * happy path is a database write, not a Kafka produce, so there is no consume→produce hop for EOS
 * to cover. What it needs instead is protection against the dual-write gap: if the ledger commit
 * and the Kafka publish were separate operations, a crash between them would lose the event
 * silently — the money moved, but nothing downstream knows. The outbox closes exactly that gap.
 *
 * <p>Delivery from the relay is therefore at-least-once by construction, which makes downstream
 * idempotency mandatory rather than optional. {@code journal_entries.transaction_id UNIQUE} and
 * {@code processed_messages} are the two mechanisms that make redelivery harmless.
 */
@SpringBootApplication
@EnableKafka
@EnableScheduling
public class LedgerApplication {

    public static void main(String[] args) {
        // Avro 1.12's class-security validator rejects deserialisation into an
        // untrusted package; KafkaAvroDeserializer hits it on the first message.
        if (System.getProperty("org.apache.avro.SERIALIZABLE_PACKAGES") == null) {
            System.setProperty("org.apache.avro.SERIALIZABLE_PACKAGES", "com.tip.avro");
        }
        SpringApplication.run(LedgerApplication.class, args);
    }
}
