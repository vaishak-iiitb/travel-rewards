package com.travelrewards.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.core.type.TypeReference;
import com.travelrewards.events.cardtxn.CardTransactionEventTypes;
import com.travelrewards.events.cardtxn.CardTransactionPayload;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class EventEnvelopeRoundTripTest {

    @Test
    void envelopeWithCardTransactionPayloadRoundTripsThroughJson() throws Exception {
        CardTransactionPayload payload = new CardTransactionPayload(
                "ext-txn-1", UUID.randomUUID(), UUID.randomUUID(), "Indigo Airlines", "4511", "AIRLINE", 15_000, "INR");
        EventEnvelope<CardTransactionPayload> original = new EventEnvelope<>(
                UUID.randomUUID(), CardTransactionEventTypes.CLEARED, 1, Instant.parse("2026-10-03T10:15:30.123Z"),
                "card_transaction", "txn-abc", "req-1", "evt-0", "spend-simulator", payload);

        String json = EventJsonMapper.INSTANCE.writeValueAsString(original);
        EventEnvelope<CardTransactionPayload> parsed = EventJsonMapper.INSTANCE.readValue(
                json, new TypeReference<EventEnvelope<CardTransactionPayload>>() {});

        assertThat(parsed).isEqualTo(original);
    }

    @Test
    void jsonUsesSnakeCaseFieldNames() throws Exception {
        CardTransactionPayload payload = new CardTransactionPayload("x", UUID.randomUUID(), UUID.randomUUID(), "m", "1234", "DINING", 100, "INR");
        EventEnvelope<CardTransactionPayload> envelope = new EventEnvelope<>(
                UUID.randomUUID(), CardTransactionEventTypes.AUTHORIZED, 1, Instant.now(),
                "card_transaction", "txn-1", null, null, "spend-simulator", payload);

        String json = EventJsonMapper.INSTANCE.writeValueAsString(envelope);

        assertThat(json).contains("\"event_id\"", "\"event_type\"", "\"event_version\"", "\"occurred_at\"",
                "\"aggregate_type\"", "\"aggregate_id\"", "\"amount_paise\"", "\"external_txn_id\"");
    }

    @Test
    void nullCorrelationAndCausationIdsAreOmittedNotNull() throws Exception {
        CardTransactionPayload payload = new CardTransactionPayload("x", UUID.randomUUID(), UUID.randomUUID(), "m", "1234", "DINING", 100, "INR");
        EventEnvelope<CardTransactionPayload> envelope = new EventEnvelope<>(
                UUID.randomUUID(), CardTransactionEventTypes.AUTHORIZED, 1, Instant.now(),
                "card_transaction", "txn-1", null, null, "spend-simulator", payload);

        String json = EventJsonMapper.INSTANCE.writeValueAsString(envelope);

        assertThat(json).doesNotContain("correlation_id").doesNotContain("causation_id");
    }

    @Test
    void unknownFieldsInIncomingJsonAreToleratedNotRejected() throws Exception {
        String jsonWithExtraField = "{"
                + "\"event_id\":\"" + UUID.randomUUID() + "\","
                + "\"event_type\":\"card.transaction.cleared\","
                + "\"event_version\":1,"
                + "\"occurred_at\":\"2026-10-03T10:15:30.123Z\","
                + "\"aggregate_type\":\"card_transaction\","
                + "\"aggregate_id\":\"txn-1\","
                + "\"producer\":\"spend-simulator\","
                + "\"a_brand_new_field_from_a_future_producer_version\":\"ignore me\","
                + "\"payload\":{\"external_txn_id\":\"x\",\"card_id\":\"" + UUID.randomUUID() + "\",\"user_id\":\""
                + UUID.randomUUID() + "\",\"merchant_name\":\"m\",\"mcc\":\"1234\",\"category\":\"DINING\",\"amount_paise\":100,\"currency\":\"INR\"}"
                + "}";

        EventEnvelope<CardTransactionPayload> parsed = EventJsonMapper.INSTANCE.readValue(
                jsonWithExtraField, new TypeReference<EventEnvelope<CardTransactionPayload>>() {});

        assertThat(parsed.eventType()).isEqualTo("card.transaction.cleared");
    }

    @Test
    void eventVersionMustBeAtLeastOne() {
        CardTransactionPayload payload = new CardTransactionPayload("x", UUID.randomUUID(), UUID.randomUUID(), "m", "1234", "DINING", 100, "INR");
        assertThatThrownBy(() -> new EventEnvelope<>(
                UUID.randomUUID(), CardTransactionEventTypes.AUTHORIZED, 0, Instant.now(),
                "card_transaction", "txn-1", null, null, "spend-simulator", payload))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
