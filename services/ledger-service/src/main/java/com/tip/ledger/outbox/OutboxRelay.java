package com.tip.ledger.outbox;

import com.tip.avro.LedgerEvent;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.avro.io.DecoderFactory;
import org.apache.avro.specific.SpecificDatumReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Drains the outbox to {@code ledger.events}.
 *
 * <p>This is the second half of the transactional outbox pattern. The ledger writes the event
 * durably inside its own transaction; this relay moves it onto Kafka afterwards. The relay can
 * crash, stall, or publish the same row twice — none of which loses an event, because the event is
 * already committed in the database.
 *
 * <p><b>{@code FOR UPDATE SKIP LOCKED}</b> is what makes multiple relay instances safe. Rows being
 * published by one instance are locked and simply skipped by another, so instances never contend
 * for the same work and never publish the same row concurrently.
 *
 * <p>Delivery is <b>at-least-once</b>. A crash after the Kafka send but before the
 * {@code published_at} update republishes on the next poll. That is the correct trade: duplicates
 * are cheap because {@code audit-service} dedupes on {@code (topic, partition, offset)}, whereas a
 * lost event is unrecoverable.
 *
 * <p>Polling rather than Debezium CDC: one fewer container, and the poll lag is itself a useful
 * metric to graph. Debezium is the production-grade answer and the README says so.
 */
@Component
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private static final int BATCH_SIZE = 500;

    private final JdbcTemplate jdbc;
    private final KafkaTemplate<String, LedgerEvent> template;
    private final String topic;
    private final Counter published;
    private final Counter errors;
    private final AtomicLong pendingRows = new AtomicLong();
    private final AtomicLong relayLagSeconds = new AtomicLong();

    /**
     * Lets a test endpoint stop the relay without stopping the service, so CE-07 can show the
     * outbox backing up under load and then draining cleanly on resume.
     */
    private final AtomicBoolean enabled = new AtomicBoolean(true);

    public OutboxRelay(JdbcTemplate jdbc,
                       KafkaTemplate<String, LedgerEvent> template,
                       @Value("${tip.ledger.events-topic:ledger.events}") String topic,
                       MeterRegistry registry) {
        this.jdbc = jdbc;
        this.template = template;
        this.topic = topic;
        this.published = Counter.builder("tip_outbox_published_total")
                .description("Outbox rows published to Kafka").register(registry);
        this.errors = Counter.builder("tip_outbox_relay_errors_total")
                .description("Relay publish failures").register(registry);

        Gauge.builder("tip_outbox_pending_rows", pendingRows, AtomicLong::get)
                .description("Unpublished outbox rows. Climbing while commits continue means the "
                        + "relay is down -- this is the dual-write failure made visible.")
                .register(registry);
        Gauge.builder("tip_outbox_relay_lag_seconds", relayLagSeconds, AtomicLong::get)
                .description("Age of the oldest unpublished outbox row").register(registry);
        Gauge.builder("tip_outbox_relay_enabled", enabled, b -> b.get() ? 1 : 0)
                .description("0 while the relay is paused for a chaos experiment")
                .register(registry);
    }

    @Scheduled(fixedDelayString = "${tip.ledger.outbox.poll-interval-ms:200}")
    public void drain() {
        if (!enabled.get()) {
            refreshGauges();
            return;
        }
        try {
            int sent = publishBatch();
            if (sent > 0 && log.isDebugEnabled()) {
                log.debug("Relayed {} outbox rows", sent);
            }
        } catch (Exception e) {
            errors.increment();
            log.warn("Outbox relay poll failed; rows stay unpublished and will retry", e);
        } finally {
            refreshGauges();
        }
    }

    /**
     * One relay poll, in its own transaction so the row lock is held for the whole batch.
     *
     * <p>The Kafka send is synchronous and completes before {@code published_at} is stamped. Doing
     * it the other way round would mark rows published that had not been, converting an
     * at-least-once relay into a lossy one.
     */
    @Transactional
    public int publishBatch() {
        List<Row> rows = jdbc.query(
                """
                SELECT id, aggregate_id, payload
                  FROM outbox
                 WHERE published_at IS NULL
                 ORDER BY id
                 LIMIT ?
                   FOR UPDATE SKIP LOCKED
                """,
                (rs, n) -> new Row(rs.getLong("id"), rs.getString("aggregate_id"),
                        rs.getBytes("payload")),
                BATCH_SIZE);

        if (rows.isEmpty()) {
            return 0;
        }

        List<Long> sentIds = new ArrayList<>(rows.size());
        for (Row row : rows) {
            LedgerEvent event = decode(row.payload());
            // Keyed by accountRef so ledger events for one account stay ordered
            // on a single partition, matching every other topic in the pipeline.
            template.send(topic, event.getAccountRef(), event).join();
            sentIds.add(row.id());
        }

        jdbc.batchUpdate(
                "UPDATE outbox SET published_at = now() WHERE id = ?",
                sentIds.stream().map(id -> new Object[] {id}).toList());

        published.increment(sentIds.size());
        return sentIds.size();
    }

    private void refreshGauges() {
        try {
            Long pending = jdbc.queryForObject(
                    "SELECT count(*) FROM outbox WHERE published_at IS NULL", Long.class);
            pendingRows.set(pending == null ? 0 : pending);

            Long lag = jdbc.queryForObject(
                    """
                    SELECT COALESCE(EXTRACT(EPOCH FROM (now() - MIN(created_at)))::bigint, 0)
                      FROM outbox WHERE published_at IS NULL
                    """,
                    Long.class);
            relayLagSeconds.set(lag == null ? 0 : lag);
        } catch (Exception e) {
            // Gauges are diagnostics; failing to refresh them must not take the
            // relay down.
            log.debug("Could not refresh outbox gauges", e);
        }
    }

    private record Row(long id, String aggregateId, byte[] payload) {}

    private static LedgerEvent decode(byte[] payload) {
        try {
            return new SpecificDatumReader<>(LedgerEvent.class)
                    .read(null, DecoderFactory.get().binaryDecoder(payload, null));
        } catch (IOException e) {
            throw new IllegalStateException("Could not decode an outbox payload", e);
        }
    }

    /** Test hook for CE-07. */
    public void pause() {
        enabled.set(false);
        log.warn("Outbox relay PAUSED; rows will accumulate until resumed");
    }

    /** Test hook for CE-07. */
    public void resume() {
        enabled.set(true);
        log.warn("Outbox relay RESUMED");
    }

    public boolean isEnabled() {
        return enabled.get();
    }

    public long pendingRows() {
        return pendingRows.get();
    }
}
