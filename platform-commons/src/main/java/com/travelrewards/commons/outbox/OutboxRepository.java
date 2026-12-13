package com.travelrewards.commons.outbox;

import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Appends rows to the {@code outbox} table. Deliberately has no "publish"
 * method here - that belongs to the polling publisher built in S11, which
 * owns the {@code SELECT ... FOR UPDATE SKIP LOCKED} / mark-published logic.
 * This repository's only job is: insert, in whatever transaction the caller
 * is already in, so the event write is atomic with the business write it
 * describes (ADR-13). Callers get atomicity for free by using the same
 * {@link JdbcClient} / connection as the rest of their transactional method -
 * this class does not open or manage transactions itself.
 */
public class OutboxRepository {

    private final JdbcClient jdbcClient;

    public OutboxRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    public void append(OutboxRecord record) {
        jdbcClient.sql("""
                INSERT INTO outbox (event_id, topic, aggregate_type, aggregate_id, payload, headers)
                VALUES (:eventId, :topic, :aggregateType, :aggregateId, CAST(:payload AS JSONB), CAST(:headers AS JSONB))
                """)
                .param("eventId", record.eventId())
                .param("topic", record.topic())
                .param("aggregateType", record.aggregateType())
                .param("aggregateId", record.aggregateId())
                .param("payload", record.payloadJson())
                .param("headers", record.headersJson())
                .update();
    }

    public boolean existsByEventId(UUID eventId) {
        // Postgres COUNT(*) is bigint -> JDBC Long, not Integer; cast in SQL
        // rather than widening the Java-side type, since these counts are
        // always small in practice.
        Integer count = jdbcClient.sql("SELECT COUNT(*)::int FROM outbox WHERE event_id = :eventId")
                .param("eventId", eventId)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    /** Used by S11's publisher tests and by anyone wanting to assert "nothing pending" after a scenario. */
    public int countUnpublished() {
        Integer count = jdbcClient.sql("SELECT COUNT(*)::int FROM outbox WHERE published_at IS NULL")
                .query(Integer.class)
                .single();
        return count == null ? 0 : count;
    }

    /**
     * Retention (ADR-13): deletes rows <b>published</b> before {@code cutoff}, 1,000 per statement.
     * Unpublished rows are never deleted, however old: a deleted unsent event is lost for good.
     *
     * @return rows deleted
     */
    public int deletePublishedBefore(java.time.Instant cutoff) {
        int total = 0;
        int n;
        do {
            n = jdbcClient.sql("""
                    DELETE FROM outbox WHERE id IN (
                        SELECT id FROM outbox WHERE published_at IS NOT NULL AND published_at < :cutoff ORDER BY id LIMIT 1000)
                    """)
                    .param("cutoff", java.sql.Timestamp.from(cutoff))
                    .update();
            total += n;
        } while (n == 1000);
        return total;
    }
}
