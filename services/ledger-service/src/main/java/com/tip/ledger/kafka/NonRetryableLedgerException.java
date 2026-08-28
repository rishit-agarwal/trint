package com.tip.ledger.kafka;

/**
 * A record that can never succeed, however many times it is replayed.
 *
 * <p>The distinction matters operationally. Retrying a permanently invalid record does not fix it;
 * it stalls the partition behind a message that will fail identically forever. Classifying it here
 * routes it to the DLT immediately, so the partition keeps draining -- which is exactly what
 * chaos experiment CE-05 asserts.
 */
public class NonRetryableLedgerException extends RuntimeException {

    public NonRetryableLedgerException(String message) {
        super(message);
    }

    public NonRetryableLedgerException(String message, Throwable cause) {
        super(message, cause);
    }
}
