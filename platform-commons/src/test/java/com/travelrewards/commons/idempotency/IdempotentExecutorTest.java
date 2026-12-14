package com.travelrewards.commons.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.travelrewards.commons.error.BadRequestException;
import com.travelrewards.commons.error.ConflictException;
import com.travelrewards.commons.error.ValidationException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * The executor's promise: for one (scope, key), the action's effect commits at most once,
 * and every caller gets the same answer. The "effect" here is a row in a scratch table,
 * written through the same DataSource so it joins the executor's transaction.
 */
@Testcontainers
class IdempotentExecutorTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    static DataSource dataSource;
    static JdbcClient jdbc;
    static IdempotentExecutor executor;
    static final ObjectMapper MAPPER = new ObjectMapper().setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);

    record Body(String someValue) {}

    @BeforeAll
    static void setUp() {
        Flyway.configure().dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration").load().migrate();
        dataSource = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        jdbc = JdbcClient.create(dataSource);
        jdbc.sql("CREATE TABLE effects (id BIGSERIAL PRIMARY KEY, key TEXT NOT NULL)").update();
        executor = new IdempotentExecutor(new IdempotencyService(jdbc), dataSource, MAPPER);
    }

    private static int effects(String key) {
        return jdbc.sql("SELECT COUNT(*)::int FROM effects WHERE key = :k").param("k", key).query(Integer.class).single();
    }

    private static ResponseEntity<?> writeEffect(String key) {
        jdbc.sql("INSERT INTO effects (key) VALUES (:k)").param("k", key).update();
        return ResponseEntity.status(201).body(new Body("v-" + key));
    }

    @Test
    void theSecondCallReplaysTheStoredResponseWithoutRunningTheAction() {
        String key = UUID.randomUUID().toString();
        ResponseEntity<String> first = executor.execute("svc", key, Map.of("op", "x"), () -> writeEffect(key));
        ResponseEntity<String> second = executor.execute("svc", key, Map.of("op", "x"), () -> writeEffect(key));

        assertThat(effects(key)).isEqualTo(1);
        assertThat(first.getStatusCode().value()).isEqualTo(201);
        assertThat(first.getHeaders().getFirst(IdempotentExecutor.REPLAYED_HEADER)).isEqualTo("false");
        assertThat(first.getBody()).contains("\"some_value\"");
        assertThat(second.getStatusCode().value()).isEqualTo(201);
        assertThat(second.getHeaders().getFirst(IdempotentExecutor.REPLAYED_HEADER)).isEqualTo("true");
        assertThat(second.getBody()).contains("\"some_value\"").contains("v-" + key);
    }

    @Test
    void theSameKeyWithADifferentRequestIsRejected() {
        String key = UUID.randomUUID().toString();
        executor.execute("svc", key, Map.of("amount", 10), () -> writeEffect(key));
        assertThatThrownBy(() -> executor.execute("svc", key, Map.of("amount", 11), () -> writeEffect(key)))
                .isInstanceOf(ValidationException.class).hasMessageContaining("different request");
        assertThat(effects(key)).isEqualTo(1);
    }

    @Test
    void isCompletedIsTrueOnlyAfterASuccessfulCommit() {
        String key = UUID.randomUUID().toString();
        assertThat(executor.isCompleted("svc", key)).isFalse();
        assertThatThrownBy(() -> executor.execute("svc", key, Map.of("op", "x"), () -> {
            throw new ConflictException("NOPE", "failed");
        })).isInstanceOf(ConflictException.class);
        assertThat(executor.isCompleted("svc", key)).as("a failure stores nothing").isFalse();
        executor.execute("svc", key, Map.of("op", "x"), () -> writeEffect(key));
        assertThat(executor.isCompleted("svc", key)).isTrue();
        assertThat(executor.isCompleted("other", key)).as("scoped").isFalse();
    }

    @Test
    void keysAreScopedPerCaller() {
        String key = UUID.randomUUID().toString();
        executor.execute("caller-a", key, Map.of("op", "x"), () -> writeEffect(key));
        executor.execute("caller-b", key, Map.of("op", "x"), () -> writeEffect(key));
        assertThat(effects(key)).isEqualTo(2);
    }

    /** Break-it: with begin() in its own transaction, the retry gets IN_PROGRESS (409) forever instead of running. */
    @Test
    void aFailedActionLeavesNoKeyBehindSoARetryRunsIt() {
        String key = UUID.randomUUID().toString();
        assertThatThrownBy(() -> executor.execute("svc", key, Map.of("op", "x"), () -> {
            writeEffect(key);
            throw new ConflictException("NOPE", "business rule failed");
        })).isInstanceOf(ConflictException.class).hasMessageContaining("business rule");
        assertThat(effects(key)).isZero();

        ResponseEntity<String> retry = executor.execute("svc", key, Map.of("op", "x"), () -> writeEffect(key));
        assertThat(retry.getStatusCode().value()).isEqualTo(201);
        assertThat(effects(key)).isEqualTo(1);
    }

    @Test
    void concurrentRequestsWithOneKeyRunTheActionOnceAndAllGetTheSameAnswer() throws Exception {
        int threads = 8;
        String key = UUID.randomUUID().toString();
        AtomicInteger actionRuns = new AtomicInteger();
        CyclicBarrier barrier = new CyclicBarrier(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<ResponseEntity<String>>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return executor.execute("svc", key, Map.of("op", "x"), () -> {
                        actionRuns.incrementAndGet();
                        ResponseEntity<?> r = writeEffect(key);
                        sleep(100); // hold the transaction open so the others really wait on the key
                        return r;
                    });
                }));
            }
            List<ResponseEntity<String>> responses = new ArrayList<>();
            for (Future<ResponseEntity<String>> f : futures) {
                responses.add(f.get(30, TimeUnit.SECONDS));
            }
            assertThat(actionRuns.get()).isEqualTo(1);
            assertThat(effects(key)).isEqualTo(1);
            assertThat(responses).allSatisfy(r -> {
                assertThat(r.getStatusCode().value()).isEqualTo(201);
                assertThat(r.getBody()).contains("v-" + key);
            });
            assertThat(responses).filteredOn(r -> "true".equals(r.getHeaders().getFirst(IdempotentExecutor.REPLAYED_HEADER)))
                    .hasSize(threads - 1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void aMissingOrMalformedKeyIsABadRequest() {
        assertThatThrownBy(() -> executor.execute("svc", null, Map.of(), () -> ResponseEntity.ok().build()))
                .isInstanceOf(BadRequestException.class).hasMessageContaining("required");
        assertThatThrownBy(() -> executor.execute("svc", "has space", Map.of(), () -> ResponseEntity.ok().build()))
                .isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> executor.execute("svc", "k".repeat(256), Map.of(), () -> ResponseEntity.ok().build()))
                .isInstanceOf(BadRequestException.class);
    }

    @Test
    void anEmptyBodyIsStoredAndReplayedAsEmpty() {
        String key = UUID.randomUUID().toString();
        executor.execute("svc", key, Map.of(), () -> ResponseEntity.noContent().build());
        ResponseEntity<String> replay = executor.execute("svc", key, Map.of(), () -> ResponseEntity.noContent().build());
        assertThat(replay.getStatusCode().value()).isEqualTo(204);
        assertThat(replay.getBody()).isNull();
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
