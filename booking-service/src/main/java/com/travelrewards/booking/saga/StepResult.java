package com.travelrewards.booking.saga;

import java.util.Map;

/** What a step reports. Exceptions thrown by a step are treated as {@link Retry}. */
public sealed interface StepResult {

    /** Done; {@code context} entries (ids from the remote side, a PNR) are merged into the saga context. */
    record Done(Map<String, Object> context) implements StepResult {}

    /** Not known to have happened (timeout, 5xx, connection refused): run the same step again later. */
    record Retry(String reason) implements StepResult {}

    /** Definitively did not happen, for a business reason that a retry will not change. */
    record Failed(String reason) implements StepResult {}

    static Done done() {
        return new Done(Map.of());
    }

    static Done done(Map<String, Object> context) {
        return new Done(context);
    }
}
