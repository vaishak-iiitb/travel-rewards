package com.travelrewards.booking.saga;

import java.util.Map;
import java.util.UUID;

/**
 * What a step sees: the saga and booking ids, the attempt number of this step, and the context
 * JSON (written at booking time, plus what earlier steps added). Read-only; steps return additions.
 */
public record SagaContext(UUID sagaId, UUID bookingId, int attempt, Map<String, Object> values) {

    public long getLong(String key) {
        Object v = values.get(key);
        return v == null ? 0 : ((Number) v).longValue();
    }

    public String getString(String key) {
        Object v = values.get(key);
        return v == null ? null : v.toString();
    }

    public UUID getUuid(String key) {
        String v = getString(key);
        return v == null ? null : UUID.fromString(v);
    }

    /** A stable idempotency key for one remote operation of this saga, the same on every retry. */
    public String idempotencyKey(String operation) {
        return "saga-" + sagaId + "-" + operation;
    }
}
