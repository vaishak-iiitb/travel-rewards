package com.travelrewards.commons.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** ADR-13 polling publisher against real Postgres. The "broker" is a recording fake sender. */
@Testcontainers
class OutboxPublisherTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    static final Clock CLOCK = Clock.fixed(Instant.parse("2026-06-15T00:00:00Z"), ZoneOffset.UTC);
    static DataSource dataSource;
    static JdbcClient jdbc;
    static OutboxRepository outbox;

    /** A JVM Error, so the publisher's per-row catch (Exception) does not swallow it: it models a process crash. */
    static class Crash extends Error {
        Crash() {
            super("simulated crash after send, before commit");
        }
    }

    @BeforeAll
    static void setUp() {
        Flyway.configure().dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration").load().migrate();
        dataSource = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        jdbc = JdbcClient.create(dataSource);
        outbox = new OutboxRepository(jdbc);
    }

    @BeforeEach
    void drain() {
        OutboxPublisher drainer = publisher(row -> { });
        while (drainer.publishBatch() > 0) {
            // keep going until nothing is pending
        }
    }

    @Test
    void publishesPendingRowsInIdOrderAndMarksThemPublished() {
        List<UUID> ids = append(5);
        List<UUID> sent = new ArrayList<>();
        OutboxPublisher publisher = publisher(row -> sent.add(row.eventId()));

        assertThat(publisher.publishBatch()).isEqualTo(5);
        assertThat(sent).containsExactlyElementsOf(ids);
        assertThat(ids).allMatch(publisher::isPublished);
        assertThat(publisher.publishBatch()).isZero();
        assertThat(publisher.unpublishedCount()).isZero();
    }

    @Test
    void respectsTheBatchSize() {
        append(7);
        OutboxPublisher publisher = new OutboxPublisher(jdbc, dataSource, row -> { }, CLOCK, 3);
        assertThat(publisher.publishBatch()).isEqualTo(3);
        assertThat(publisher.publishBatch()).isEqualTo(3);
        assertThat(publisher.publishBatch()).isEqualTo(1);
        assertThat(publisher.publishBatch()).isZero();
    }

    @Test
    void aCrashAfterSendingButBeforeCommitResendsTheSameEventIds() {
        List<UUID> ids = append(2);
        List<UUID> sent = new ArrayList<>();
        AtomicBoolean crashed = new AtomicBoolean();
        OutboxPublisher crashing = publisher(row -> {
            sent.add(row.eventId());
            if (sent.size() == 2 && crashed.compareAndSet(false, true)) {
                throw new Crash();
            }
        });

        assertThatThrownBy(crashing::publishBatch).isInstanceOf(Crash.class);
        assertThat(outbox.countUnpublished()).as("nothing marked: the tx rolled back").isEqualTo(2);

        assertThat(crashing.publishBatch()).isEqualTo(2);
        // At-least-once: both events went out twice, with the SAME event ids, so consumers can dedupe.
        assertThat(sent).containsExactly(ids.get(0), ids.get(1), ids.get(0), ids.get(1));
    }

    @Test
    void aFailedSendStopsTheBatchAndThatRowIsRetriedFirstSoOrderIsKept() {
        List<UUID> ids = append(3);
        List<UUID> sent = new ArrayList<>();
        AtomicBoolean failedOnce = new AtomicBoolean();
        OutboxPublisher publisher = publisher(row -> {
            if (row.eventId().equals(ids.get(1)) && failedOnce.compareAndSet(false, true)) {
                throw new IllegalStateException("broker unavailable");
            }
            sent.add(row.eventId());
        });

        assertThat(publisher.publishBatch()).isEqualTo(1);
        assertThat(publisher.isPublished(ids.get(0))).isTrue();
        assertThat(publisher.isPublished(ids.get(1))).isFalse();
        assertThat(publisher.publishBatch()).isEqualTo(2);
        assertThat(sent).containsExactlyElementsOf(ids);
    }

    @Test
    void publishesNothingWhileAnotherInstanceHoldsTheLeaderLock() throws Exception {
        append(1);
        OutboxPublisher publisher = publisher(row -> { });
        try (Connection other = dataSource.getConnection()) {
            other.setAutoCommit(false);
            try (Statement st = other.createStatement()) {
                st.execute("SELECT pg_advisory_xact_lock(" + OutboxPublisher.LOCK_KEY + ")");
            }
            assertThat(publisher.publishBatch()).isZero();
            other.rollback(); // the "other instance" finishes its batch
        }
        assertThat(publisher.publishBatch()).isEqualTo(1);
    }

    @Test
    void fourConcurrentPublishersSendEveryEventExactlyOnceAndInOrder() throws Exception {
        List<UUID> ids = append(300);
        List<UUID> sent = Collections.synchronizedList(new ArrayList<>());
        int threads = 4;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CyclicBarrier barrier = new CyclicBarrier(threads);
        List<Future<?>> futures = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            OutboxPublisher publisher = new OutboxPublisher(jdbc, dataSource, row -> sent.add(row.eventId()), CLOCK, 25);
            futures.add(pool.submit(() -> {
                barrier.await();
                long deadline = System.currentTimeMillis() + 30_000;
                while (outbox.countUnpublished() > 0 && System.currentTimeMillis() < deadline) {
                    publisher.publishBatch();
                }
                return null;
            }));
        }
        for (Future<?> f : futures) {
            f.get();
        }
        pool.shutdown();

        assertThat(sent).containsExactlyElementsOf(ids); // no duplicates, no gaps, id order
    }

    @Test
    void cleanupDeletesOnlyRowsPublishedBeforeTheRetentionWindow() {
        List<UUID> ids = append(3);
        publisher(row -> { }).publishBatch();
        jdbc.sql("UPDATE outbox SET published_at = :old WHERE event_id = :e")
                .param("old", java.sql.Timestamp.from(CLOCK.instant().minus(Duration.ofDays(8))))
                .param("e", ids.get(0)).update();
        UUID pending = append(1).get(0);

        int deleted = publisher(row -> { }).cleanup(Duration.ofDays(7));

        assertThat(deleted).isEqualTo(1);
        assertThat(outbox.existsByEventId(ids.get(0))).isFalse();
        assertThat(outbox.existsByEventId(ids.get(1))).isTrue();
        assertThat(outbox.existsByEventId(pending)).as("unpublished rows are never cleaned up").isTrue();
    }

    @Test
    void reportsLag() {
        OutboxPublisher publisher = publisher(row -> { });
        assertThat(publisher.oldestUnpublishedAge()).isEqualTo(Duration.ZERO);
        append(1);
        jdbc.sql("UPDATE outbox SET created_at = :t WHERE published_at IS NULL")
                .param("t", java.sql.Timestamp.from(CLOCK.instant().minusSeconds(90))).update();
        assertThat(publisher.oldestUnpublishedAge()).isEqualTo(Duration.ofSeconds(90));
        assertThat(publisher.unpublishedCount()).isEqualTo(1);
    }

    static OutboxPublisher publisher(OutboxSender sender) {
        return new OutboxPublisher(jdbc, dataSource, sender, CLOCK, 100);
    }

    static List<UUID> append(int n) {
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            UUID id = UUID.randomUUID();
            outbox.append(new OutboxRecord(id, "test.topic", "test", "agg-" + (i % 3), "{\"n\":" + i + "}"));
            ids.add(id);
        }
        return ids;
    }
}
