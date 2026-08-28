package com.tip.avro;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.avro.io.BinaryDecoder;
import org.apache.avro.io.BinaryEncoder;
import org.apache.avro.io.DecoderFactory;
import org.apache.avro.io.EncoderFactory;
import org.apache.avro.specific.SpecificDatumReader;
import org.apache.avro.specific.SpecificDatumWriter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Wire-format tests for the shared schemas.
 *
 * <p>These are cheap but not ceremonial: the source columns the fraud model reads travel in the
 * cardFeatures / numericFeatures maps, and a map whose values are nullable unions is exactly the
 * shape that tends to break silently on a schema change.
 */
class SchemaRoundTripTest {

    private static <T> byte[] encode(T record, SpecificDatumWriter<T> writer) throws Exception {
        var out = new ByteArrayOutputStream();
        BinaryEncoder encoder = EncoderFactory.get().binaryEncoder(out, null);
        writer.write(record, encoder);
        encoder.flush();
        return out.toByteArray();
    }

    private static RawTransaction sampleRaw() {
        Map<String, String> card = new HashMap<>();
        card.put("ProductCD", "W");
        card.put("card4", "visa");
        // A null value inside the map, which the nullable-union values type must carry.
        card.put("R_emaildomain", null);

        Map<String, Double> numeric = new HashMap<>();
        numeric.put("TransactionAmt", 68.5);
        numeric.put("C1", 1.0);
        numeric.put("D15", null);

        return RawTransaction.newBuilder()
                .setTransactionId("tx-1")
                .setAccountRef("acct-abc123")
                .setMerchantRef("merch-def456")
                .setEventTimeMillis(Instant.ofEpochMilli(1_700_000_000_000L))
                .setAmountMinor(6850L)
                .setCurrency("USD")
                .setProductCd("W")
                .setCardFeatures(card)
                .setEmailDomain("gmail.com")
                .setDeviceInfo(null)
                .setNumericFeatures(numeric)
                .setProducerSeq(42L)
                .setLabelIsFraud(null)
                .build();
    }

    @Test
    @DisplayName("RawTransaction survives a binary round trip, nulls inside maps included")
    void rawTransactionRoundTrips() throws Exception {
        RawTransaction original = sampleRaw();

        byte[] bytes = encode(original, new SpecificDatumWriter<>(RawTransaction.class));
        BinaryDecoder decoder = DecoderFactory.get().binaryDecoder(bytes, null);
        RawTransaction decoded = new SpecificDatumReader<>(RawTransaction.class).read(null, decoder);

        assertThat(decoded).isEqualTo(original);
        assertThat(decoded.getCardFeatures()).containsEntry("card4", "visa");
        // The null-valued entries must survive as present-but-null, not vanish.
        assertThat(decoded.getCardFeatures()).containsEntry("R_emaildomain", null);
        assertThat(decoded.getNumericFeatures()).containsEntry("D15", null);
    }

    @Test
    @DisplayName("Strings generate as java.lang.String, not Avro Utf8")
    void stringsAreJavaStrings() {
        // Utf8 would compare false against a String literal, which is a subtle and
        // very annoying source of failing equals() checks in service code.
        assertThat(sampleRaw().getTransactionId()).isInstanceOf(String.class);
        assertThat(sampleRaw().getAccountRef()).isEqualTo("acct-abc123");
    }

    @Test
    @DisplayName("timestamp-millis maps to java.time.Instant")
    void timestampIsInstant() {
        assertThat(sampleRaw().getEventTimeMillis())
                .isInstanceOf(Instant.class)
                .isEqualTo(Instant.ofEpochMilli(1_700_000_000_000L));
    }

    @Test
    @DisplayName("ScoredTransaction carries a null score when DEGRADED")
    void degradedCarriesNullScore() throws Exception {
        // The pipeline must never drop a transaction because the model is unhealthy;
        // DEGRADED is how that outcome is represented on the wire.
        ScoredTransaction scored =
                ScoredTransaction.newBuilder()
                        .setTransactionId("tx-2")
                        .setAccountRef("acct-abc123")
                        .setMerchantRef("merch-def456")
                        .setEventTimeMillis(Instant.ofEpochMilli(1_700_000_000_000L))
                        .setAmountMinor(6850L)
                        .setCurrency("USD")
                        .setProductCd("W")
                        .setCardFeatures(Map.of())
                        .setEmailDomain(null)
                        .setDeviceInfo(null)
                        .setNumericFeatures(Map.of())
                        .setProducerSeq(43L)
                        .setLabelIsFraud(null)
                        .setRiskScore(null)
                        .setDecision(Decision.DEGRADED)
                        .setModelVersion("unavailable")
                        .setScoringLatencyMicros(0L)
                        .setScoredAtMillis(Instant.ofEpochMilli(1_700_000_001_000L))
                        .build();

        byte[] bytes = encode(scored, new SpecificDatumWriter<>(ScoredTransaction.class));
        ScoredTransaction decoded =
                new SpecificDatumReader<>(ScoredTransaction.class)
                        .read(null, DecoderFactory.get().binaryDecoder(bytes, null));

        assertThat(decoded.getRiskScore()).isNull();
        assertThat(decoded.getDecision()).isEqualTo(Decision.DEGRADED);
    }

    @Test
    @DisplayName("LedgerEvent carries balanced double-entry lines")
    void ledgerEventCarriesBalancedLines() throws Exception {
        LedgerEvent event =
                LedgerEvent.newBuilder()
                        .setEventId("evt-1")
                        .setEntryId(1L)
                        .setTransactionId("tx-1")
                        .setAccountRef("acct-abc123")
                        .setAmountMinor(6850L)
                        .setDecision("APPROVE")
                        .setCommittedAtMillis(Instant.ofEpochMilli(1_700_000_002_000L))
                        .setLines(
                                List.of(
                                        JournalLine.newBuilder()
                                                .setLineId(1L)
                                                .setAccountRef("acct-abc123")
                                                .setDirection(Direction.DEBIT)
                                                .setAmountMinor(6850L)
                                                .build(),
                                        JournalLine.newBuilder()
                                                .setLineId(2L)
                                                .setAccountRef("merch-def456")
                                                .setDirection(Direction.CREDIT)
                                                .setAmountMinor(6850L)
                                                .build()))
                        .build();

        byte[] bytes = encode(event, new SpecificDatumWriter<>(LedgerEvent.class));
        LedgerEvent decoded =
                new SpecificDatumReader<>(LedgerEvent.class)
                        .read(null, DecoderFactory.get().binaryDecoder(bytes, null));

        assertThat(decoded).isEqualTo(event);

        long debits =
                decoded.getLines().stream()
                        .filter(l -> l.getDirection() == Direction.DEBIT)
                        .mapToLong(JournalLine::getAmountMinor)
                        .sum();
        long credits =
                decoded.getLines().stream()
                        .filter(l -> l.getDirection() == Direction.CREDIT)
                        .mapToLong(JournalLine::getAmountMinor)
                        .sum();
        assertThat(debits).isEqualTo(credits);
    }
}
