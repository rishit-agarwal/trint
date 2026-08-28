package com.tip.audit.kafka;

import com.tip.avro.LedgerEvent;
import com.tip.audit.service.AuditService;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

/**
 * Consumes ledger events and dead letters into the append-only audit log.
 *
 * <p>Acked only after the database write commits. Since delivery is at-least-once and the service
 * dedupes on Kafka coordinates, a redelivery after a crash is recognised and dropped rather than
 * double-appended.
 */
@Component
public class LedgerEventListener {

    private static final Logger log = LoggerFactory.getLogger(LedgerEventListener.class);

    private final AuditService auditService;

    public LedgerEventListener(AuditService auditService) {
        this.auditService = auditService;
    }

    @KafkaListener(
            topics = "${tip.audit.events-topic:ledger.events}",
            groupId = "${spring.kafka.consumer.group-id:audit}",
            containerFactory = "auditListenerContainerFactory")
    public void onLedgerEvent(ConsumerRecord<String, LedgerEvent> record, Acknowledgment ack) {
        auditService.recordLedgerEvent(
                record.value(), record.topic(), record.partition(), record.offset());
        ack.acknowledge();
    }

    @KafkaListener(
            topics = "${tip.audit.dlt-topic:transactions.scored.DLT}",
            groupId = "${spring.kafka.consumer.group-id:audit}-dlt",
            containerFactory = "deadLetterListenerContainerFactory")
    public void onDeadLetter(ConsumerRecord<String, Object> record, Acknowledgment ack) {
        // The reason is set by the ledger's DeadLetterPublishingRecoverer. Read
        // from the header rather than re-deriving it: the header records why the
        // message actually failed, which a later inspection cannot reconstruct.
        String reason = headerAsString(record, "kafka_dlt-exception-message");
        String transactionId = extractTransactionId(record.value());

        auditService.recordDeadLetter(
                transactionId, reason, record.topic(), record.partition(), record.offset());
        ack.acknowledge();
    }

    private static String headerAsString(ConsumerRecord<String, ?> record, String key) {
        var header = record.headers().lastHeader(key);
        return header == null ? "unknown" : new String(header.value());
    }

    private static String extractTransactionId(Object value) {
        if (value instanceof com.tip.avro.ScoredTransaction scored) {
            return scored.getTransactionId();
        }
        // A record that failed to deserialise arrives as raw bytes; its identity
        // is then its Kafka coordinates, which the caller already has.
        return "undeserializable";
    }
}
