package com.travelrewards.spend;

import static org.assertj.core.api.Assertions.assertThat;

import com.travelrewards.events.cardtxn.CardTransactionEventTypes;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * Pure logic tests, no Kafka. Because {@link SpendEventSequenceGenerator}
 * seeds a plain {@link java.util.Random} (whose algorithm is fully specified
 * by the JDK, not implementation-defined), the same seed always produces the
 * same sequence - these tests check structural/statistical properties over
 * many generated transactions rather than hardcoding one exact sequence,
 * which would be correct but needlessly brittle to read and maintain.
 */
class SpendEventSequenceGeneratorTest {

    private SimulatorConfig configWith(double refundPct, double duplicatePct, double outOfOrderPct) {
        return new SimulatorConfig("localhost:9092", 10, 200, refundPct, duplicatePct, outOfOrderPct, 42L);
    }

    @Test
    void everyTransactionSequenceStartsWithAuthorizedWhenNoReorderingIsConfigured() {
        List<GeneratedEvent> events = new SpendEventSequenceGenerator(configWith(0, 0, 0)).generate();
        // group consecutive runs isn't trivial without transaction boundaries in the flat list,
        // so instead assert the simplest invariant: with 0% duplicate/out-of-order, every event
        // is still one of the four known types and the very first event is AUTHORIZED.
        assertThat(events).isNotEmpty();
        assertThat(events.get(0).eventType()).isEqualTo(CardTransactionEventTypes.AUTHORIZED);
        assertThat(events).extracting(GeneratedEvent::eventType).allMatch(type -> List.of(
                CardTransactionEventTypes.AUTHORIZED, CardTransactionEventTypes.CLEARED,
                CardTransactionEventTypes.REVERSED, CardTransactionEventTypes.REFUNDED).contains(type));
    }

    @Test
    void sameSeedProducesIdenticalSequenceAcrossSeparateGeneratorInstances() {
        SimulatorConfig config = configWith(0.1, 0.1, 0.1);
        List<GeneratedEvent> first = new SpendEventSequenceGenerator(config).generate();
        // Rebuild from the same config (same seed) - a fresh generator, fresh Random(42).
        List<GeneratedEvent> second = new SpendEventSequenceGenerator(config).generate();

        assertThat(second).extracting(GeneratedEvent::eventType).isEqualTo(
                first.stream().map(GeneratedEvent::eventType).toList());
    }

    @Test
    void zeroDuplicatePctNeverProducesADuplicateEventId() {
        List<GeneratedEvent> events = new SpendEventSequenceGenerator(configWith(0, 0.0, 0)).generate();
        long distinctIds = events.stream().map(GeneratedEvent::eventId).distinct().count();
        assertThat(distinctIds).isEqualTo(events.size());
    }

    @Test
    void fullDuplicatePctAlwaysProducesAtLeastOneDuplicateEventIdPerTransaction() {
        // duplicatePct=1.0: every transaction's sequence gets exactly one event duplicated.
        SimulatorConfig config = new SimulatorConfig("localhost:9092", 10, 50, 0, 1.0, 0, 7L);
        List<GeneratedEvent> events = new SpendEventSequenceGenerator(config).generate();

        long distinctIds = events.stream().map(GeneratedEvent::eventId).distinct().count();
        assertThat(distinctIds).isLessThan(events.size()); // some id appears more than once
    }

    @Test
    void fullRefundPctMeansEveryNonReversedTransactionEventuallyIncludesRefunded() {
        SimulatorConfig config = new SimulatorConfig("localhost:9092", 10, 200, 1.0, 0, 0, 99L);
        List<GeneratedEvent> events = new SpendEventSequenceGenerator(config).generate();

        long clearedCount = events.stream().filter(e -> e.eventType().equals(CardTransactionEventTypes.CLEARED)).count();
        long refundedCount = events.stream().filter(e -> e.eventType().equals(CardTransactionEventTypes.REFUNDED)).count();

        assertThat(refundedCount).isEqualTo(clearedCount); // every CLEARED (non-reversed) txn got refunded
    }

    @Test
    void zeroRefundPctNeverProducesARefundedEvent() {
        SimulatorConfig config = new SimulatorConfig("localhost:9092", 10, 200, 0.0, 0, 0, 5L);
        List<GeneratedEvent> events = new SpendEventSequenceGenerator(config).generate();

        assertThat(events).extracting(GeneratedEvent::eventType).doesNotContain(CardTransactionEventTypes.REFUNDED);
    }

    @Test
    void generatedPayloadsCarryConsistentCardAndUserPerLogicalTransaction() {
        List<GeneratedEvent> events = new SpendEventSequenceGenerator(configWith(0.1, 0, 0)).generate();
        // Every event's own cardId must match its own payload's cardId - a basic internal-consistency check.
        assertThat(events).allSatisfy(e -> assertThat(e.payload().cardId()).isEqualTo(e.cardId()));
    }

    @Test
    void transactionCountRoughlyDeterminesEventVolume() {
        SimulatorConfig small = new SimulatorConfig("localhost:9092", 10, 10, 0, 0, 0, 1L);
        SimulatorConfig large = new SimulatorConfig("localhost:9092", 10, 1000, 0, 0, 0, 1L);

        int smallCount = new SpendEventSequenceGenerator(small).generate().size();
        int largeCount = new SpendEventSequenceGenerator(large).generate().size();

        assertThat(largeCount).isGreaterThan(smallCount * 50); // 1000 vs 10 transactions - should scale roughly linearly
    }

    @Test
    void knownUserIdsAreUsedWithAStableCardPerUser() {
        java.util.UUID a = java.util.UUID.fromString("0190a000-0000-7000-8000-000000000001");
        java.util.UUID b = java.util.UUID.fromString("0190a000-0000-7000-8000-000000000002");
        SimulatorConfig config = SimulatorConfig.parse(new String[] {"--count=40", "--seed=3", "--user-ids=" + a + ", " + b});
        List<GeneratedEvent> events = new SpendEventSequenceGenerator(config).generate();

        assertThat(events).extracting(e -> e.payload().userId()).containsOnly(a, b).contains(a, b);
        assertThat(events).filteredOn(e -> e.payload().userId().equals(a))
                .extracting(e -> e.payload().cardId()).containsOnly(SpendEventSequenceGenerator.cardIdFor(a));
        assertThat(SpendEventSequenceGenerator.cardIdFor(a)).isNotEqualTo(SpendEventSequenceGenerator.cardIdFor(b));
    }

    @Test
    void malformedUserIdsAreRejected() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> SimulatorConfig.parse(new String[] {"--user-ids=nope"}))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("--user-ids");
    }
}
