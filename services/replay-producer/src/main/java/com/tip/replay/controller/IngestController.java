package com.tip.replay.controller;

import com.tip.avro.RawTransaction;
import com.tip.replay.service.TransactionPublisher;
import jakarta.validation.constraints.NotBlank;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The ingest facade, and the test-orchestration controls.
 *
 * <p>This exists so a load generator can drive arbitrary rates. Replay mode paces itself by the
 * data's own timestamps and therefore cannot be used to find a throughput ceiling -- it would
 * measure the dataset rather than the system.
 */
@RestController
public class IngestController {

    private final TransactionPublisher publisher;

    public IngestController(TransactionPublisher publisher) {
        this.publisher = publisher;
    }

    /** Payload shape k6 sends: an optional id plus the raw source columns. */
    public record IngestRequest(String transactionId, Map<String, Object> fields) {}

    @PostMapping("/ingest")
    public ResponseEntity<Map<String, Object>> ingest(@RequestBody IngestRequest request) {
        String id = request.transactionId() == null || request.transactionId().isBlank()
                ? UUID.randomUUID().toString()
                : request.transactionId();
        RawTransaction tx = publisher.build(id, request.fields() == null ? Map.of() : request.fields());
        publisher.publish(tx);
        return ResponseEntity.accepted().body(Map.of(
                "transactionId", id,
                "accountRef", tx.getAccountRef(),
                "producerSeq", tx.getProducerSeq()));
    }

    @PostMapping("/ingest/batch")
    public ResponseEntity<Map<String, Object>> ingestBatch(@RequestBody List<IngestRequest> batch) {
        int published = 0;
        for (IngestRequest request : batch) {
            String id = request.transactionId() == null || request.transactionId().isBlank()
                    ? UUID.randomUUID().toString()
                    : request.transactionId();
            publisher.publish(publisher.build(id, request.fields() == null ? Map.of() : request.fields()));
            published++;
        }
        return ResponseEntity.accepted().body(Map.of("published", published));
    }

    /**
     * Sets the duplicate-injection ratio for the exactly-once demonstration.
     *
     * <p>At 0.05, journal entries must equal the count of DISTINCT transaction ids produced, and
     * suppressed duplicates should sit near 5% of the total. That is the cleanest available
     * demonstration that redelivery cannot double-post.
     */
    @PostMapping("/control/duplicate-ratio")
    public Map<String, Object> setDuplicateRatio(@RequestParam double ratio) {
        publisher.setDuplicateRatio(ratio);
        return Map.of("duplicateRatio", publisher.duplicateRatio());
    }

    @GetMapping("/control/status")
    public Map<String, Object> status() {
        return Map.of(
                "duplicateRatio", publisher.duplicateRatio(),
                "totalProduced", publisher.totalProduced());
    }
}
