package com.tip.replay;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Feeds {@code transactions.raw}, in two deliberately separate modes.
 *
 * <p><b>Replay mode</b> streams the held-out test split in original {@code TransactionDT} order,
 * with inter-message delay scaled by a speed factor. This is realistic traffic, and it is what the
 * fraud-metrics and reconciliation runs use.
 *
 * <p><b>Ingest mode</b> exposes {@code POST /ingest} and publishes immediately. This exists purely
 * so a load generator can drive arbitrary, controllable rates.
 *
 * <p>They are separate on purpose. Using the replay clock as a load generator would conflate "how
 * fast the data says to go" with "how fast the system can go" — the first is a property of the
 * dataset, the second is the thing being measured. Keeping them apart is what makes the throughput
 * numbers mean anything.
 */
@SpringBootApplication
@EnableScheduling
public class ReplayProducerApplication {

    public static void main(String[] args) {
        if (System.getProperty("org.apache.avro.SERIALIZABLE_PACKAGES") == null) {
            System.setProperty("org.apache.avro.SERIALIZABLE_PACKAGES", "com.tip.avro");
        }
        SpringApplication.run(ReplayProducerApplication.class, args);
    }
}
