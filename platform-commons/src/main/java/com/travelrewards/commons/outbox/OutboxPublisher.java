package com.travelrewards.commons.outbox;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Polling outbox publisher (ADR-13). One call publishes one batch:
 * <pre>
 * BEGIN
 *   pg_try_advisory_xact_lock(LOCK_KEY)        -- not the leader? publish nothing
 *   SELECT ... WHERE published_at IS NULL ORDER BY id LIMIT n FOR UPDATE SKIP LOCKED
 *   send each row synchronously, in id order
 *   UPDATE outbox SET published_at = now WHERE id IN (sent rows)
 * COMMIT
 * </pre>
 * <b>At-least-once.</b> A crash after a send but before COMMIT re-sends the
 * same rows (same event id) on the next batch. Consumers must dedupe by event id.
 *
 * <p><b>Ordering.</b> With several publisher instances and only
 * {@code SKIP LOCKED}, two batches could be sent concurrently and reorder
 * events for one aggregate. The advisory lock makes exactly one publisher
 * active at a time per database, so rows go out in {@code id} (commit)
 * order. It is transaction-scoped, so a crashed leader's lock is released
 * with its connection. Nothing leaks into the connection pool, unlike the
 * session-level {@code pg_try_advisory_lock}.
 *
 * <p>If a send fails mid-batch, the rows already sent are still marked
 * published (to avoid needless duplicates), the batch stops there, and the
 * failed row is retried first next time, so order is kept.
 */
public class OutboxPublisher {

    /** Arbitrary constant; each service has its own database, so one key per database is enough. */
    public static final long LOCK_KEY = 0x0B0C5_7001L;
    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);

    private final JdbcClient jdbc;
    private final OutboxSender sender;
    private final Clock clock;
    private final int batchSize;
    private final TransactionTemplate tx;

    public OutboxPublisher(JdbcClient jdbc, DataSource dataSource, OutboxSender sender, Clock clock, int batchSize) {
        if (batchSize < 1) {
            throw new IllegalArgumentException("batchSize must be >= 1");
        }
        this.jdbc = jdbc;
        this.sender = sender;
        this.clock = clock;
        this.batchSize = batchSize;
        this.tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    /** @return rows published by this call (0 if nothing pending, or another instance is the active publisher) */
    public int publishBatch() {
        Integer published = tx.execute(status -> {
            Boolean leader = jdbc.sql("SELECT pg_try_advisory_xact_lock(:key)").param("key", LOCK_KEY)
                    .query(Boolean.class).single();
            if (!Boolean.TRUE.equals(leader)) {
                return 0;
            }
            List<OutboxRow> rows = jdbc.sql("""
                    SELECT id, event_id, topic, aggregate_type, aggregate_id, payload::text AS payload,
                           headers::text AS headers, created_at
                    FROM outbox
                    WHERE published_at IS NULL
                    ORDER BY id
                    LIMIT :limit
                    FOR UPDATE SKIP LOCKED
                    """)
                    .param("limit", batchSize)
                    .query((rs, n) -> new OutboxRow(rs.getLong("id"), (UUID) rs.getObject("event_id"),
                            rs.getString("topic"), rs.getString("aggregate_type"), rs.getString("aggregate_id"),
                            rs.getString("payload"), rs.getString("headers"),
                            rs.getTimestamp("created_at").toInstant()))
                    .list();

            List<Long> sent = new ArrayList<>(rows.size());
            for (OutboxRow row : rows) {
                try {
                    sender.send(row);
                } catch (Exception e) {
                    log.warn("Outbox send failed for id={} event_id={} topic={}; will retry next batch: {}",
                            row.id(), row.eventId(), row.topic(), e.toString());
                    break;
                }
                sent.add(row.id());
            }
            if (!sent.isEmpty()) {
                jdbc.sql("UPDATE outbox SET published_at = :now WHERE id IN (:ids)")
                        .param("now", Timestamp.from(clock.instant()))
                        .param("ids", sent)
                        .update();
            }
            return sent.size();
        });
        return published == null ? 0 : published;
    }

    /** Deletes rows published more than {@code retention} ago (ADR-13 cleanup). @return rows deleted */
    public int cleanup(Duration retention) {
        return jdbc.sql("DELETE FROM outbox WHERE published_at IS NOT NULL AND published_at < :cutoff")
                .param("cutoff", Timestamp.from(clock.instant().minus(retention)))
                .update();
    }

    public int unpublishedCount() {
        return jdbc.sql("SELECT COUNT(*)::int FROM outbox WHERE published_at IS NULL").query(Integer.class).single();
    }

    /** Age of the oldest unpublished row (outbox lag), or zero when nothing is pending. */
    public Duration oldestUnpublishedAge() {
        return jdbc.sql("SELECT MIN(created_at) FROM outbox WHERE published_at IS NULL")
                .query((rs, n) -> {
                    Timestamp ts = rs.getTimestamp(1);
                    return ts == null ? Duration.ZERO : Duration.between(ts.toInstant(), clock.instant());
                })
                .single();
    }

    /** For tests and diagnostics: true once the event has been marked published. */
    public boolean isPublished(UUID eventId) {
        return jdbc.sql("SELECT COUNT(*)::int FROM outbox WHERE event_id = :e AND published_at IS NOT NULL")
                .param("e", eventId).query(Integer.class).single() > 0;
    }
}
