package com.travelrewards.rewards.messaging;

import java.time.Duration;
import java.util.random.RandomGenerator;

/**
 * Exponential backoff with "equal jitter": the delay for attempt n is
 * uniformly random in [cap/2, cap], where cap = min(max, base * 2^(n-1)).
 * The jitter spreads out retries from many consumers that failed at the
 * same moment (e.g. after a DB failover), so they don't retry in lockstep
 * and hammer the recovering database. Keeping half the cap as a floor
 * guarantees some real wait, unlike "full jitter", which can pick 0.
 */
public final class Backoff {

    private final long baseMillis;
    private final long maxMillis;
    private final RandomGenerator random;

    public Backoff(Duration base, Duration max, RandomGenerator random) {
        if (base.isNegative() || base.isZero() || max.compareTo(base) < 0) {
            throw new IllegalArgumentException("need 0 < base <= max, got base=" + base + " max=" + max);
        }
        this.baseMillis = base.toMillis();
        this.maxMillis = max.toMillis();
        this.random = random;
    }

    /** @param attempt 1 for the first retry */
    public long delayMillis(int attempt) {
        if (attempt < 1) {
            throw new IllegalArgumentException("attempt must be >= 1, got " + attempt);
        }
        int shift = Math.min(attempt - 1, 30);
        long cap = baseMillis > (maxMillis >> shift) ? maxMillis : Math.min(maxMillis, baseMillis << shift);
        long floor = cap / 2;
        return floor + random.nextLong(cap - floor + 1);
    }
}
