package com.travelrewards.rewards.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.HashSet;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

class BackoffTest {

    final Backoff backoff = new Backoff(Duration.ofMillis(100), Duration.ofMillis(1_000), new Random(42));

    @Test
    void delayDoublesPerAttemptWithinEqualJitterBounds() {
        for (int i = 0; i < 500; i++) {
            assertThat(backoff.delayMillis(1)).isBetween(50L, 100L);
            assertThat(backoff.delayMillis(2)).isBetween(100L, 200L);
            assertThat(backoff.delayMillis(3)).isBetween(200L, 400L);
            assertThat(backoff.delayMillis(4)).isBetween(400L, 800L);
        }
    }

    @Test
    void delayIsCappedAndNeverOverflowsForHugeAttempts() {
        for (int attempt : new int[] {5, 10, 31, 64, Integer.MAX_VALUE}) {
            assertThat(backoff.delayMillis(attempt)).isBetween(500L, 1_000L);
        }
    }

    @Test
    void jitterActuallyVaries() {
        Set<Long> seen = new HashSet<>();
        for (int i = 0; i < 50; i++) {
            seen.add(backoff.delayMillis(3));
        }
        assertThat(seen).hasSizeGreaterThan(10);
    }

    @Test
    void sameSeedGivesTheSameSequence() {
        Backoff a = new Backoff(Duration.ofMillis(100), Duration.ofSeconds(1), new Random(7));
        Backoff b = new Backoff(Duration.ofMillis(100), Duration.ofSeconds(1), new Random(7));
        for (int i = 1; i <= 10; i++) {
            assertThat(a.delayMillis(i)).isEqualTo(b.delayMillis(i));
        }
    }

    @Test
    void rejectsBadArguments() {
        assertThatThrownBy(() -> backoff.delayMillis(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Backoff(Duration.ZERO, Duration.ofSeconds(1), new Random()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Backoff(Duration.ofSeconds(2), Duration.ofSeconds(1), new Random()))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
