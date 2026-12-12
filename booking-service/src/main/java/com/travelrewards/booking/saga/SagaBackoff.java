package com.travelrewards.booking.saga;

import java.time.Duration;
import java.util.random.RandomGenerator;

/**
 * Delay before retry number {@code attempt} (1-based): exponential from {@code base}, capped, with
 * "equal jitter" (half fixed, half random) so sagas that failed together do not retry together.
 */
public class SagaBackoff {

    private final Duration base;
    private final Duration cap;
    private final RandomGenerator random;

    public SagaBackoff(Duration base, Duration cap, RandomGenerator random) {
        this.base = base;
        this.cap = cap;
        this.random = random;
    }

    public Duration delay(int attempt) {
        int exponent = Math.min(Math.max(attempt - 1, 0), 30);
        long ceiling = Math.min(cap.toMillis(), base.toMillis() << exponent);
        long half = ceiling / 2;
        return Duration.ofMillis(half + (half == 0 ? 0 : random.nextLong(half + 1)));
    }
}
