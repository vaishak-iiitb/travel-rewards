package com.travelrewards.commons.outbox;

import java.time.Instant;
import java.util.UUID;

/** An unpublished outbox row as the publisher reads it. {@code id} is the BIGSERIAL that defines publish order. */
public record OutboxRow(long id, UUID eventId, String topic, String aggregateType, String aggregateId,
                        String payloadJson, String headersJson, Instant createdAt) {
}
