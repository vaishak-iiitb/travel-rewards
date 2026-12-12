package com.travelrewards.spend;

import com.travelrewards.events.cardtxn.CardTransactionEventTypes;
import com.travelrewards.events.cardtxn.CardTransactionPayload;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;

/**
 * Pure, deterministic generator: given a {@link SimulatorConfig} (which
 * carries the seed), produces the same sequence of {@link GeneratedEvent}s
 * every time. No Kafka, no I/O - this is what makes "seeded RNG produces
 * expected sequences" testable without a broker (the live-publish proof is
 * {@code KafkaEventPublisher}'s job, exercised separately against
 * Testcontainers Kafka).
 *
 * <p>Per logical transaction: always starts AUTHORIZED, then either
 * REVERSED (a small fixed chance - not a CLI flag, kept simple since the
 * blueprint only names refund/duplicate/out-of-order as configurable) or
 * CLEARED, optionally followed by REFUNDED ({@code refundPct}). Then, with
 * {@code outOfOrderPct} chance, the first two events in the sequence are
 * swapped (simulates redelivery/network reordering); with
 * {@code duplicatePct} chance, one random event in the sequence is
 * duplicated in place (same {@code eventId} both times - a true duplicate,
 * not a new event, for exercising consumer dedupe in S10).
 */
public class SpendEventSequenceGenerator {

    private static final double REVERSAL_CHANCE = 0.03;

    private final SimulatorConfig config;
    private final Random random;
    private final List<UUID> cardIds;
    private final List<UUID> userIds;

    public SpendEventSequenceGenerator(SimulatorConfig config) {
        this.config = config;
        this.random = new Random(config.seed());
        this.cardIds = new ArrayList<>();
        this.userIds = new ArrayList<>();
        if (!config.userIds().isEmpty()) {
            // Known users: one card each, with an id derived from the user id so reruns reuse the same card.
            for (UUID userId : config.userIds()) {
                userIds.add(userId);
                cardIds.add(cardIdFor(userId));
            }
        } else {
            for (int i = 0; i < config.userCount(); i++) {
                userIds.add(UUID.randomUUID());
                cardIds.add(UUID.randomUUID());
            }
        }
    }

    static UUID cardIdFor(UUID userId) {
        return UUID.nameUUIDFromBytes(("simulated-card:" + userId).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    public List<GeneratedEvent> generate() {
        List<GeneratedEvent> all = new ArrayList<>();
        for (int i = 0; i < config.transactionCount(); i++) {
            all.addAll(generateOneTransaction());
        }
        return all;
    }

    private List<GeneratedEvent> generateOneTransaction() {
        int userIndex = random.nextInt(userIds.size());
        UUID userId = userIds.get(userIndex);
        UUID cardId = cardIds.get(userIndex);
        CardTransactionPayload payload = randomPayload(cardId, userId);

        List<GeneratedEvent> seq = new ArrayList<>();
        seq.add(new GeneratedEvent(UUID.randomUUID(), CardTransactionEventTypes.AUTHORIZED, cardId, payload));

        if (random.nextDouble() < REVERSAL_CHANCE) {
            seq.add(new GeneratedEvent(UUID.randomUUID(), CardTransactionEventTypes.REVERSED, cardId, payload));
        } else {
            seq.add(new GeneratedEvent(UUID.randomUUID(), CardTransactionEventTypes.CLEARED, cardId, payload));
            if (random.nextDouble() < config.refundPct()) {
                seq.add(new GeneratedEvent(UUID.randomUUID(), CardTransactionEventTypes.REFUNDED, cardId, payload));
            }
        }

        if (seq.size() >= 2 && random.nextDouble() < config.outOfOrderPct()) {
            var tmp = seq.get(0);
            seq.set(0, seq.get(1));
            seq.set(1, tmp);
        }

        if (random.nextDouble() < config.duplicatePct()) {
            int idx = random.nextInt(seq.size());
            seq.add(idx, seq.get(idx));
        }

        return seq;
    }

    private CardTransactionPayload randomPayload(UUID cardId, UUID userId) {
        String[] categories = {"AIRLINE", "HOTEL", "DINING", "GROCERY", "FUEL", "CAR_RENTAL"};
        String category = categories[random.nextInt(categories.length)];
        long amountPaise = 500 + random.nextInt(50_000);
        return new CardTransactionPayload(
                "ext-" + UUID.randomUUID(), cardId, userId, "Merchant " + random.nextInt(1000),
                String.valueOf(4000 + random.nextInt(5000)), category, amountPaise, "INR");
    }
}
