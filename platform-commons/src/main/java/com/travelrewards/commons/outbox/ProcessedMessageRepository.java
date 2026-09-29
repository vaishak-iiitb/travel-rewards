package com.travelrewards.commons.outbox;

import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Consumer-side dedupe (ADR-14): {@code INSERT ... ON CONFLICT DO NOTHING} in
 * the same transaction as the consumer's business effect. If zero rows are
 * inserted, this message was already processed by this consumer and the
 * caller must skip re-applying the effect. Combined with manual Kafka offset
 * commit (commit only after the DB transaction succeeds), this makes
 * at-least-once delivery become exactly-once *effect*.
 *
 * <p>Keyed by {@code (consumer, message_id)} - not just {@code message_id} -
 * so two different consumer groups reading the same topic each get their own
 * independent dedupe history.
 */
public class ProcessedMessageRepository {

    private final JdbcClient jdbcClient;

    public ProcessedMessageRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    /** @return true if this is the first time (consumer, messageId) has been seen; false if it's a duplicate. */
    public boolean tryInsert(String consumer, UUID messageId) {
        int rows = jdbcClient.sql("""
                INSERT INTO processed_messages (consumer, message_id)
                VALUES (:consumer, :messageId)
                ON CONFLICT DO NOTHING
                """)
                .param("consumer", consumer)
                .param("messageId", messageId)
                .update();
        return rows == 1;
    }
}
