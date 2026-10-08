package com.travelrewards.events;

import java.time.Instant;
import java.util.UUID;

/**
 * The versioned envelope every event in this project is wrapped in
 * (ADR-11). {@code correlationId}/{@code causationId} are nullable - a
 * standalone producer like spend-simulator has no upstream request to
 * trace back to; a saga step publishing an event (S19-22) will set both.
 *
 * <p>Compatibility rules (enforced by convention + {@link EventJsonMapper}'s
 * settings, not by code that can reject a bad producer): add fields only,
 * never rename or remove one, bump {@code eventVersion} for a breaking
 * change and dual-publish during migration. Consumers must ignore unknown
 * fields rather than fail on them - this is what lets a producer add a
 * field before every consumer has been updated to read it.
 */
public record EventEnvelope<T>(
        UUID eventId,
        String eventType,
        int eventVersion,
        Instant occurredAt,
        String aggregateType,
        String aggregateId,
        String correlationId,
        String causationId,
        String producer,
        T payload) {

    public EventEnvelope {
        if (eventVersion < 1) {
            throw new IllegalArgumentException("eventVersion must be >= 1, got: " + eventVersion);
        }
    }
}
