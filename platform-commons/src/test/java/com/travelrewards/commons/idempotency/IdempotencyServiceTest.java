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

    @BeforeAll
    static void migrateAndConnect() {
        Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration")
                .load()
                .migrate();

        DataSource dataSource = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        service = new IdempotencyService(JdbcClient.create(dataSource));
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
}
