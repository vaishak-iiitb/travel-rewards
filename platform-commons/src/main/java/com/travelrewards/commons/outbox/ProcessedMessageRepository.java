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

    /**
     * Retention: deletes dedupe rows recorded before {@code cutoff}, 1,000 per statement. Keep them longer
     * than any redelivery can arrive (Kafka retention plus DLQ replay). After that, a very late
     * redelivery is still refused by the business keys (the transaction state machine and the ledger's
     * UNIQUE (source_type, source_id)); this table is the fast, first line, not the only one.
     *
     * @return rows deleted
     */
    public int deleteProcessedBefore(java.time.Instant cutoff) {
        int total = 0;
        int n;
        do {
            n = jdbcClient.sql("""
                    DELETE FROM processed_messages WHERE (consumer, message_id) IN (
                        SELECT consumer, message_id FROM processed_messages WHERE processed_at < :cutoff LIMIT 1000)
                    """)
                    .param("cutoff", java.sql.Timestamp.from(cutoff))
                    .update();
            total += n;
        } while (n == 1000);
        return total;
    }
}
