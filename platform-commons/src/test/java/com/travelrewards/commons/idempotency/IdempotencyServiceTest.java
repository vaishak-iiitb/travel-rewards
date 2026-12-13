package com.travelrewards.commons.idempotency;

import static org.assertj.core.api.Assertions.assertThat;

import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Exercises all 6 rules from ADR-20 against a real Postgres unique constraint. */
@Testcontainers
class IdempotencyServiceTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    static IdempotencyService service;
    static JdbcClient jdbc;

    @BeforeAll
    static void migrateAndConnect() {
        Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration")
                .load()
                .migrate();

        DataSource dataSource = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        jdbc = JdbcClient.create(dataSource);
        service = new IdempotencyService(jdbc);
    }

    @Test
    void firstCallForANewKeyProceeds() {
        IdempotencyOutcome outcome = service.begin("user-1", "key-new", "hash-a");
        assertThat(outcome).isInstanceOf(IdempotencyOutcome.Proceed.class);
    }

    @Test
    void secondCallWhileFirstIsStillInProgressIsRejected() {
        service.begin("user-2", "key-inflight", "hash-a"); // never completed - simulates a crashed/slow request

        IdempotencyOutcome outcome = service.begin("user-2", "key-inflight", "hash-a");
        assertThat(outcome).isInstanceOf(IdempotencyOutcome.InProgress.class);
    }

    @Test
    void afterCompleteSameKeySameHashReplaysStoredResponse() {
        service.begin("user-3", "key-done", "hash-a");
        service.complete("user-3", "key-done", 201, "{\"bookingId\":\"bk_1\"}");

        IdempotencyOutcome outcome = service.begin("user-3", "key-done", "hash-a");

        assertThat(outcome).isInstanceOf(IdempotencyOutcome.Replay.class);
        IdempotencyOutcome.Replay replay = (IdempotencyOutcome.Replay) outcome;
        assertThat(replay.responseStatus()).isEqualTo(201);
        assertThat(replay.responseBodyJson()).contains("bk_1");
    }

    @Test
    void sameKeyDifferentHashIsAPayloadMismatch() {
        service.begin("user-4", "key-reused", "hash-a");
        service.complete("user-4", "key-reused", 201, "{}");

        IdempotencyOutcome outcome = service.begin("user-4", "key-reused", "hash-B-different");

        assertThat(outcome).isInstanceOf(IdempotencyOutcome.PayloadMismatch.class);
    }

    @Test
    void sameKeyDifferentHashWhileStillInProgressIsStillAMismatchNotInProgress() {
        // Mismatch is checked before status, so a bad-payload retry against an
        // in-flight request is reported as 422, not 409 - the caller learns
        // their payload is wrong immediately rather than being told to just wait.
        service.begin("user-5", "key-inflight-mismatch", "hash-a");

        IdempotencyOutcome outcome = service.begin("user-5", "key-inflight-mismatch", "hash-different");

        assertThat(outcome).isInstanceOf(IdempotencyOutcome.PayloadMismatch.class);
    }

    @Test
    void differentScopesWithTheSameKeyAreCompletelyIndependent() {
        IdempotencyOutcome first = service.begin("scope-A", "shared-key", "hash-a");
        IdempotencyOutcome second = service.begin("scope-B", "shared-key", "hash-a");

        assertThat(first).isInstanceOf(IdempotencyOutcome.Proceed.class);
        assertThat(second).isInstanceOf(IdempotencyOutcome.Proceed.class);
    }

    @Test
    void concurrentBeginForTheSameKeyOnlyLetsOneCallerProceed() throws Exception {
        String scope = "user-concurrent";
        String key = "key-race";
        String hash = "hash-a";
        int attempts = 20;

        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(attempts);
        java.util.concurrent.CyclicBarrier barrier = new java.util.concurrent.CyclicBarrier(attempts);
        java.util.List<java.util.concurrent.Future<IdempotencyOutcome>> futures = new java.util.ArrayList<>();

        for (int i = 0; i < attempts; i++) {
            futures.add(pool.submit(() -> {
                barrier.await();
                return service.begin(scope, key, hash);
            }));
        }

        long proceedCount = 0;
        for (var future : futures) {
            if (future.get() instanceof IdempotencyOutcome.Proceed) {
                proceedCount++;
            }
        }
        pool.shutdown();

        assertThat(proceedCount).isEqualTo(1);
    }

    static void ageKey(String scope, String key, java.time.Instant createdAt) {
        jdbc.sql("UPDATE idempotency_keys SET created_at = :t WHERE scope = :s AND idem_key = :k")
                .param("t", java.sql.Timestamp.from(createdAt)).param("s", scope).param("k", key).update();
    }

    static int keysIn(String scope) {
        return jdbc.sql("SELECT COUNT(*)::int FROM idempotency_keys WHERE scope = :s").param("s", scope).query(Integer.class).single();
    }

    /**
     * Retention: only COMPLETED keys older than the cutoff go, in batches; a purged key then runs as a new
     * request. Break-it: without the status filter the IN_PROGRESS key was deleted too.
     */
    @Test
    void purgeDeletesOnlyOldCompletedKeysInBatches() {
        String scope = "purge-" + java.util.UUID.randomUUID();
        java.time.Instant cutoff = java.time.Instant.parse("2026-06-10T00:00:00Z");
        for (int i = 0; i < 5; i++) {
            service.begin(scope, "old-" + i, "h");
            service.complete(scope, "old-" + i, 201, "{}");
            ageKey(scope, "old-" + i, cutoff.minusSeconds(60 + i));
        }
        service.begin(scope, "recent", "h");
        service.complete(scope, "recent", 201, "{}");
        ageKey(scope, "recent", cutoff.plusSeconds(1));
        service.begin(scope, "inflight", "h");
        ageKey(scope, "inflight", cutoff.minusSeconds(3600));

        // other tests' keys carry now() and are untouched by this cutoff
        assertThat(service.purgeCompletedBefore(cutoff, 2)).as("3 batches: 2 + 2 + 1").isEqualTo(5);
        assertThat(keysIn(scope)).as("recent + in progress remain").isEqualTo(2);
        assertThat(service.purgeCompletedBefore(cutoff, 2)).isZero();

        assertThat(service.begin(scope, "old-0", "different-hash"))
                .as("a purged key is a brand-new key").isInstanceOf(IdempotencyOutcome.Proceed.class);
    }

    @Test
    void retentionShorterThanADayIsRefused() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new IdempotencyKeyCleanup(service, java.time.Clock.systemUTC(),
                java.time.Duration.ofHours(23), new io.micrometer.core.instrument.simple.SimpleMeterRegistry()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theCleanupJobUsesTheClockAndRetention() {
        String scope = "job-" + java.util.UUID.randomUUID();
        service.begin(scope, "k", "h");
        service.complete(scope, "k", 200, "{}");
        java.time.Instant created = java.time.Instant.parse("2026-01-01T00:00:00Z");
        ageKey(scope, "k", created);
        var meters = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        java.time.Duration week = java.time.Duration.ofDays(7);
        new IdempotencyKeyCleanup(service, java.time.Clock.fixed(created.plus(week), java.time.ZoneOffset.UTC), week, meters).run();
        assertThat(keysIn(scope)).as("exactly 7 days old: not yet").isEqualTo(1);
        new IdempotencyKeyCleanup(service, java.time.Clock.fixed(created.plus(week).plusMillis(1), java.time.ZoneOffset.UTC), week, meters).run();
        assertThat(keysIn(scope)).isZero();
        assertThat(meters.counter("idempotency.keys.purged").count()).isGreaterThanOrEqualTo(1);
    }
}
