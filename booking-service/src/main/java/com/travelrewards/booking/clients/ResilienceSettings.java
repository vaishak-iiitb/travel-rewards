package com.travelrewards.booking.clients;

import java.time.Duration;

/**
 * Per-downstream knobs (ADR-23). Defaults: connect 500 ms, read 2 s; 3 attempts in line with
 * exponential backoff from 100 ms and 50% jitter; breaker opens at 50% failures over the last 20
 * calls (at least 10 recorded) and probes again after 10 s; at most 10 calls in flight, a caller
 * waits up to 50 ms for a slot.
 */
public record ResilienceSettings(Duration connectTimeout, Duration readTimeout, int maxAttempts, Duration firstBackoff,
                                 int breakerWindow, int breakerMinimumCalls, float breakerFailureRatePct,
                                 Duration breakerOpenFor, int maxConcurrent, Duration maxWaitForSlot) {

    public static ResilienceSettings defaults() {
        return new ResilienceSettings(Duration.ofMillis(500), Duration.ofSeconds(2), 3, Duration.ofMillis(100),
                20, 10, 50f, Duration.ofSeconds(10), 10, Duration.ofMillis(50));
    }
}
