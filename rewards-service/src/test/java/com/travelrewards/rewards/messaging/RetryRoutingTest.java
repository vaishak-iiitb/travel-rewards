package com.travelrewards.rewards.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import com.travelrewards.events.cardtxn.CardTransactionTopics;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class RetryRoutingTest {

    static final ConsumerProperties PROPS = new ConsumerProperties(
            Duration.ofSeconds(5), Duration.ofMinutes(1), 4, 3, Duration.ofMillis(200), Duration.ofSeconds(2));
    static final long NOW = 1_000_000L;

    @ParameterizedTest(name = "{0} after {1} hops -> {2} (attempt {3}, delay {4} ms)")
    @CsvSource({
            "OUT_OF_ORDER, 0, card.transactions.retry.5s, 1, 5000",
            "OUT_OF_ORDER, 1, card.transactions.retry.1m, 2, 60000",
            "OUT_OF_ORDER, 3, card.transactions.retry.1m, 4, 60000",
            "TRANSIENT,    0, card.transactions.retry.5s, 1, 5000",
            "TRANSIENT,    2, card.transactions.retry.1m, 3, 60000",
    })
    void retryableFailuresClimbTheLadder(FailureKind kind, int previous, String topic, int attempts, long delay) {
        RetryRouting.Route route = RetryRouting.next(kind, previous, NOW, PROPS);
        assertThat(route.topic()).isEqualTo(topic);
        assertThat(route.attempts()).isEqualTo(attempts);
        assertThat(route.notBeforeMillis()).isEqualTo(NOW + delay);
        assertThat(route.deadLetter()).isFalse();
    }

    @Test
    void retryableFailureAfterTheLastAttemptGoesToTheDlq() {
        RetryRouting.Route route = RetryRouting.next(FailureKind.OUT_OF_ORDER, 4, NOW, PROPS);
        assertThat(route.topic()).isEqualTo(CardTransactionTopics.DLQ);
        assertThat(route.attempts()).isEqualTo(4);
        assertThat(route.deadLetter()).isTrue();
    }

    @ParameterizedTest
    @CsvSource({"POISON, 0", "POISON, 2", "ILLEGAL_TRANSITION, 0", "ILLEGAL_TRANSITION, 3"})
    void nonRetryableFailuresGoStraightToTheDlq(FailureKind kind, int previous) {
        RetryRouting.Route route = RetryRouting.next(kind, previous, NOW, PROPS);
        assertThat(route.topic()).isEqualTo(CardTransactionTopics.DLQ);
        assertThat(route.notBeforeMillis()).isZero();
    }
}
