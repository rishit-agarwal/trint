package com.tip.ledger.kafka;

import com.tip.avro.ScoredTransaction;
import com.tip.ledger.service.LedgerService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

/**
 * Consumes {@code transactions.scored} and posts each transaction to the ledger.
 *
 * <p><b>Acknowledgment is manual and happens only after the database transaction commits.</b> That
 * ordering is the entire delivery guarantee: if the service dies between the commit and the ack,
 * the message is redelivered and the unique constraint on {@code transaction_id} suppresses the
 * duplicate. If it dies before the commit, nothing was written and the redelivery does the work.
 * Either way the ledger ends up correct exactly once, without Kafka transactions.
 *
 * <p>Failure classification matters more than retry count here. A negative amount or a malformed
 * record will fail identically forever — retrying it wedges the partition, which is precisely the
 * failure CE-05 exists to disprove. Those go straight to the DLT. Genuinely transient failures
 * (the database is briefly unavailable) are worth retrying, and the error handler backs off.
 */
@Component
public class ScoredTransactionListener {

    private static final Logger log = LoggerFactory.getLogger(ScoredTransactionListener.class);

    private final LedgerService ledgerService;
    private final Counter received;
    private final Counter nonRetryable;

    public ScoredTransactionListener(LedgerService ledgerService, MeterRegistry registry) {
        this.ledgerService = ledgerService;
        this.received = Counter.builder("tip_ledger_received_total")
                .description("Scored transactions received").register(registry);
        this.nonRetryable = Counter.builder("tip_ledger_non_retryable_total")
                .description("Records rejected as permanently invalid").register(registry);
    }

    @KafkaListener(
            topics = {"${tip.ledger.input-topic:transactions.scored}",
                      "${tip.ledger.retry-topic:transactions.scored.retry}"},
            groupId = "${spring.kafka.consumer.group-id:ledger}",
            containerFactory = "ledgerListenerContainerFactory")
    public void onMessage(ScoredTransaction tx, Acknowledgment ack) {
        received.increment();

        validate(tx);

        LedgerService.Outcome outcome = ledgerService.post(tx);

        // Only now, after the DB transaction has committed. Acking first would
        // convert a crash into lost money.
        ack.acknowledge();

        if (outcome == LedgerService.Outcome.DUPLICATE_SUPPRESSED && log.isDebugEnabled()) {
            log.debug("Suppressed duplicate {}", tx.getTransactionId());
        }
    }

    /**
     * Reject records that can never succeed.
     *
     * <p>Thrown as {@link NonRetryableLedgerException} so the error handler routes straight to the
     * DLT instead of burning three retries on something that will fail the same way every time.
     */
    private void validate(ScoredTransaction tx) {
        if (tx == null) {
            nonRetryable.increment();
            throw new NonRetryableLedgerException("null record");
        }
        if (tx.getAmountMinor() <= 0) {
            nonRetryable.increment();
            throw new NonRetryableLedgerException(
                    "amountMinor must be positive, got " + tx.getAmountMinor()
                            + " for " + tx.getTransactionId());
        }
        if (tx.getTransactionId() == null || tx.getTransactionId().isBlank()) {
            nonRetryable.increment();
            throw new NonRetryableLedgerException("missing transactionId");
        }
        if (tx.getAccountRef() == null || tx.getAccountRef().isBlank()) {
            nonRetryable.increment();
            throw new NonRetryableLedgerException(
                    "missing accountRef for " + tx.getTransactionId());
        }
    }
}
