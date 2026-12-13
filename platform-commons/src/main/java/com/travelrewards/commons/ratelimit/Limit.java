package com.travelrewards.commons.ratelimit;

/**
 * A token bucket: holds up to {@code capacity} tokens (the burst) and refills at
 * {@code refillPerSecond} (the sustained rate). One request costs one token.
 */
public record Limit(int capacity, double refillPerSecond) {

    public Limit {
        if (capacity < 1 || refillPerSecond <= 0) {
            throw new IllegalArgumentException("capacity >= 1 and refillPerSecond > 0 required");
        }
    }

    /** e.g. {@code perMinute(10, 10)}: bursts of 10, then 10 per minute. */
    public static Limit perMinute(int burst, int perMinute) {
        return new Limit(burst, perMinute / 60.0);
    }
}
