package com.travelrewards.e2e.support;

import java.time.Duration;
import java.time.Instant;
import java.util.function.Supplier;

/** Polling, the only way to wait on three asynchronous services without coupling to their internals. */
public final class Wait {

    private Wait() {}

    public static void sleep(Duration d) {
        try {
            Thread.sleep(d.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** Polls every 100 ms until {@code condition} is true; fails with {@code what} after {@code timeout}. */
    public static void until(String what, Duration timeout, Supplier<Boolean> condition) {
        Instant deadline = Instant.now().plus(timeout);
        while (true) {
            if (Boolean.TRUE.equals(condition.get())) {
                return;
            }
            if (Instant.now().isAfter(deadline)) {
                throw new AssertionError("timed out after " + timeout + " waiting for: " + what);
            }
            sleep(Duration.ofMillis(100));
        }
    }
}
