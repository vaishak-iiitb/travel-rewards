package com.travelrewards.commons.outbox;

import java.util.UUID;

/**
 * One row to append to the {@code outbox} table, in the same DB transaction
 * as the business write it accompanies (ADR-13: transactional outbox). The
 * polling publisher (built in S11) later reads unpublished rows and sends
 * them to Kafka, keyed by {@code aggregateId}.
 *
 * @param payloadJson already-serialized JSON for the event envelope + payload
 * @param headersJson already-serialized JSON object of headers; defaults to "{}"
 */
public record OutboxRecord(
        UUID eventId,
        String topic,
        String aggregateType,
        String aggregateId,
        String payloadJson,
        String headersJson) {

    public OutboxRecord {
        if (headersJson == null || headersJson.isBlank()) {
            headersJson = "{}";
        }
    }

    public OutboxRecord(UUID eventId, String topic, String aggregateType, String aggregateId, String payloadJson) {
        this(eventId, topic, aggregateType, aggregateId, payloadJson, "{}");
    }
}
