package com.tip.audit.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tip.avro.LedgerEvent;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Writes the append-only audit trail.
 *
 * <p>Two independent dedupe mechanisms, deliberately:
 *
 * <ul>
 *   <li>{@code processed_messages} keyed on {@code (topic, partition, offset)} — exact, and does
 *       not require trusting the payload.
 *   <li>{@code audit_log.event_id UNIQUE} — catches the same logical event arriving via a
 *       different offset, which happens when the outbox relay republishes after a crash between
 *       the Kafka send and the {@code published_at} update.
 * </ul>
 *
 * <p>The second is not redundant with the first. The relay's at-least-once behaviour produces
 * exactly that case: the same {@code eventId}, a new Kafka offset.
 */
@Service
public class AuditService {

    private static final Logger log = LoggerFactory.getLogger(AuditService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final JdbcTemplate jdbc;
    private final Counter recorded;
    private final Counter duplicatesDropped;

    public AuditService(JdbcTemplate jdbc, MeterRegistry registry) {
        this.jdbc = jdbc;
        this.recorded = Counter.builder("tip_audit_records_total")
                .description("Events appended to the audit log").register(registry);
        this.duplicatesDropped = Counter.builder("tip_audit_duplicates_dropped_total")
                .description("Redelivered events recognised and dropped").register(registry);
    }

    /** Result of an append attempt, so the caller can distinguish new work from a redelivery. */
    public enum Outcome { RECORDED, DUPLICATE }

    @Transactional
    public Outcome recordLedgerEvent(LedgerEvent event, String topic, int partition, long offset) {
        if (alreadyProcessed(topic, partition, offset)) {
            duplicatesDropped.increment();
            return Outcome.DUPLICATE;
        }

        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("eventId", event.getEventId());
        payload.put("entryId", event.getEntryId());
        payload.put("transactionId", event.getTransactionId());
        payload.put("accountRef", event.getAccountRef());
        payload.put("amountMinor", event.getAmountMinor());
        payload.put("decision", event.getDecision());
        payload.put("committedAtMillis", event.getCommittedAtMillis().toEpochMilli());

        // ON CONFLICT rather than catching DuplicateKeyException. In PostgreSQL a unique
        // violation aborts the whole transaction, so the catch block could not have run
        // markProcessed -- every statement after the failed INSERT raises 25P02 instead.
        // Letting the database absorb the conflict keeps the transaction alive, which is
        // what makes the duplicate path here recoverable at all.
        int inserted = jdbc.update(
                "INSERT INTO audit_log (event_id, event_type, payload) VALUES (?, ?, ?::jsonb) "
                        + "ON CONFLICT (event_id) DO NOTHING",
                event.getEventId(), "LEDGER_EVENT", payload.toString());

        markProcessed(topic, partition, offset);
        if (inserted == 0) {
            // Same logical event, different offset -- the relay republished after
            // crashing between the send and the published_at update. The offset is
            // still marked, or the record would be re-examined on every restart.
            duplicatesDropped.increment();
            return Outcome.DUPLICATE;
        }
        recorded.increment();
        return Outcome.RECORDED;
    }

    @Transactional
    public Outcome recordDeadLetter(String transactionId, String reason,
                                    String topic, int partition, long offset) {
        if (alreadyProcessed(topic, partition, offset)) {
            duplicatesDropped.increment();
            return Outcome.DUPLICATE;
        }

        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("transactionId", transactionId);
        payload.put("reason", reason);
        payload.put("sourceTopic", topic);
        payload.put("sourcePartition", partition);
        payload.put("sourceOffset", offset);

        // A dead letter has no eventId of its own; its Kafka coordinates are its
        // identity, and they are unique by construction.
        String eventId = "dlt:" + topic + ":" + partition + ":" + offset;
        // ON CONFLICT for the same reason as recordLedgerEvent: a caught unique violation
        // leaves the transaction aborted and unable to mark the offset.
        int inserted = jdbc.update(
                "INSERT INTO audit_log (event_id, event_type, payload) VALUES (?, ?, ?::jsonb) "
                        + "ON CONFLICT (event_id) DO NOTHING",
                eventId, "DEAD_LETTER", payload.toString());

        markProcessed(topic, partition, offset);
        if (inserted == 0) {
            duplicatesDropped.increment();
            return Outcome.DUPLICATE;
        }
        recorded.increment();
        log.warn("Dead letter recorded: transaction={} reason={}", transactionId, reason);
        return Outcome.RECORDED;
    }

    private boolean alreadyProcessed(String topic, int partition, long offset) {
        Long n = jdbc.queryForObject(
                "SELECT count(*) FROM processed_messages "
                        + "WHERE topic = ? AND partition = ? AND offset_val = ?",
                Long.class, topic, partition, offset);
        return n != null && n > 0;
    }

    private void markProcessed(String topic, int partition, long offset) {
        jdbc.update(
                "INSERT INTO processed_messages (topic, partition, offset_val) VALUES (?, ?, ?) "
                        + "ON CONFLICT DO NOTHING",
                topic, partition, offset);
    }
}
