package com.travelrewards.commons.idempotency;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;

/**
 * The nightly idempotency-key purge (ADR-20 retention), shared by every service that stores keys; each
 * service schedules {@link #run()} with {@code idempotency.cleanup-cron}. The default retention is 7
 * days: far beyond a client's retry window and beyond the saga's (a pre-pivot saga ends within the
 * hold's 15-minute hard cap; post-pivot capture/commit are idempotent by state, not by key).
 * Counted as {@code idempotency.keys.purged}.
 */
public class IdempotencyKeyCleanup {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyKeyCleanup.class);

    private final IdempotencyService service;
    private final Clock clock;
    private final Duration retention;
    private final MeterRegistry meters;

    public IdempotencyKeyCleanup(IdempotencyService service, Clock clock, Duration retention, MeterRegistry meters) {
        if (retention.compareTo(Duration.ofHours(24)) < 0) {
            throw new IllegalArgumentException("idempotency key retention must be at least 24h, was " + retention);
        }
        this.service = service;
        this.clock = clock;
        this.retention = retention;
        this.meters = meters;
    }

    /** @return keys deleted; never throws (a failed run is logged and the next one retries) */
    public int run() {
        try {
            int n = service.purgeCompletedBefore(clock.instant().minus(retention), 1000);
            meters.counter("idempotency.keys.purged").increment(n);
            log.info("idempotency cleanup deleted {} key(s) older than {}", n, retention);
            return n;
        } catch (RuntimeException e) {
            log.warn("idempotency cleanup failed; next run retries: {}", e.toString());
            return 0;
        }
    }
}
