package com.travelrewards.booking.saga;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.random.RandomGenerator;
import org.junit.jupiter.api.Test;

class SagaBackoffTest {

    static final RandomGenerator ZERO = () -> 0L;

    @Test
    void doublesFromTheBaseUpToTheCapWithHalfOfItFixed() {
        SagaBackoff b = new SagaBackoff(Duration.ofSeconds(1), Duration.ofSeconds(60), ZERO);
        assertThat(b.delay(1)).isEqualTo(Duration.ofMillis(500));
        assertThat(b.delay(2)).isEqualTo(Duration.ofMillis(1000));
        assertThat(b.delay(3)).isEqualTo(Duration.ofMillis(2000));
        assertThat(b.delay(7)).isEqualTo(Duration.ofMillis(30_000));
        assertThat(b.delay(50)).as("capped, no overflow").isEqualTo(Duration.ofMillis(30_000));
    }

    @Test
    void jitterStaysWithinHalfAndFullOfTheCeiling() {
        SagaBackoff b = new SagaBackoff(Duration.ofSeconds(1), Duration.ofSeconds(60), RandomGenerator.of("L64X128MixRandom"));
        for (int i = 0; i < 1000; i++) {
            Duration d = b.delay(3);
            assertThat(d).isBetween(Duration.ofMillis(2000), Duration.ofMillis(4000));
        }
    }
}
