package com.travelrewards.events.rewards;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.core.type.TypeReference;
import com.travelrewards.events.EventEnvelope;
import com.travelrewards.events.EventJsonMapper;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class RewardsEventsRoundTripTest {

    @Test
    void coinsCreditedEnvelopeRoundTripsAndUsesSnakeCase() throws Exception {
        CoinsCreditedPayload payload = new CoinsCreditedPayload(
                UUID.randomUUID(), "ext-1", 105, Instant.parse("2027-06-15T00:00:00Z"),
                List.of(new CoinsCreditedPayload.Contribution("welcome-bonus", 1, 100),
                        new CoinsCreditedPayload.Contribution("base-1x", 1, 5)));
        EventEnvelope<CoinsCreditedPayload> original = new EventEnvelope<>(
                UUID.randomUUID(), RewardsEventTypes.COINS_CREDITED, 1, Instant.parse("2026-06-15T00:00:00Z"),
                "coin_wallet", payload.userId().toString(), "ext-1", UUID.randomUUID().toString(),
                "rewards-service", payload);

        String json = EventJsonMapper.INSTANCE.writeValueAsString(original);
        EventEnvelope<CoinsCreditedPayload> parsed = EventJsonMapper.INSTANCE.readValue(
                json, new TypeReference<EventEnvelope<CoinsCreditedPayload>>() {});

        assertThat(parsed).isEqualTo(original);
        assertThat(json).contains("\"external_txn_id\"", "\"expires_at\"", "\"rule_version\"", "\"contributions\"");
    }

    @Test
    void coinsClawedBackEnvelopeRoundTripsAndUsesSnakeCase() throws Exception {
        CoinsClawedBackPayload payload = new CoinsClawedBackPayload(UUID.randomUUID(), "ext-2", 10, 2, 8);
        EventEnvelope<CoinsClawedBackPayload> original = new EventEnvelope<>(
                UUID.randomUUID(), RewardsEventTypes.COINS_CLAWED_BACK, 1, Instant.parse("2026-06-15T00:00:00Z"),
                "coin_wallet", payload.userId().toString(), "ext-2", UUID.randomUUID().toString(),
                "rewards-service", payload);

        String json = EventJsonMapper.INSTANCE.writeValueAsString(original);
        EventEnvelope<CoinsClawedBackPayload> parsed = EventJsonMapper.INSTANCE.readValue(
                json, new TypeReference<EventEnvelope<CoinsClawedBackPayload>>() {});

        assertThat(parsed).isEqualTo(original);
        assertThat(json).contains("\"requested_coins\"", "\"clawed_back_coins\"", "\"shortfall_coins\"");
    }

    @Test
    void coinsExpiredEnvelopeRoundTripsAndUsesSnakeCase() throws Exception {
        CoinsExpiredPayload payload = new CoinsExpiredPayload(UUID.randomUUID(), 40, 2, Instant.parse("2027-01-01T00:00:00Z"));
        EventEnvelope<CoinsExpiredPayload> original = new EventEnvelope<>(
                UUID.randomUUID(), RewardsEventTypes.COINS_EXPIRED, 1, Instant.parse("2027-01-01T00:00:00Z"),
                "coin_wallet", payload.userId().toString(), null, null, "rewards-service", payload);

        String json = EventJsonMapper.INSTANCE.writeValueAsString(original);
        EventEnvelope<CoinsExpiredPayload> parsed = EventJsonMapper.INSTANCE.readValue(
                json, new TypeReference<EventEnvelope<CoinsExpiredPayload>>() {});

        assertThat(parsed).isEqualTo(original);
        assertThat(json).contains("\"expired_at\"", "\"lots\":2").doesNotContain("correlation_id");
    }
}
