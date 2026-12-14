package com.travelrewards.booking.saga;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** A saga_instances row. */
public record Saga(UUID id, UUID bookingId, SagaState state, int attempt, Instant nextRetryAt, long version,
                   Map<String, Object> context) {}
