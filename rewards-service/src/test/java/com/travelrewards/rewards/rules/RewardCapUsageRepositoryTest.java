package com.travelrewards.rewards.rules;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Real Postgres (ADR-25): the CTE + FOR UPDATE in {@link RewardCapUsageRepository#tryConsume}
 * is exactly the kind of Postgres-specific locking behavior H2 would hide.
 */
@Testcontainers
class RewardCapUsageRepositoryTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    static HikariDataSource dataSource;
    static RewardCapUsageRepository capUsageRepository;
    static final Clock CLOCK = Clock.fixed(Instant.parse("2026-06-15T00:00:00Z"), ZoneOffset.UTC);
    static final String PERIOD = "2026-06";

    @BeforeAll
    static void migrateAndConnect() {
        Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration")
                .load()
                .migrate();

        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(postgres.getJdbcUrl());
        config.setUsername(postgres.getUsername());
        config.setPassword(postgres.getPassword());
        config.setMaximumPoolSize(50);
        dataSource = new HikariDataSource(config);
        capUsageRepository = new RewardCapUsageRepository(JdbcClient.create(dataSource));
    }

    @AfterAll
    static void closePool() {
        dataSource.close();
    }

    @Test
    void grantsInFullWhenWellUnderCap() {
        UUID userId = UUID.randomUUID();
        long granted = capUsageRepository.tryConsume(userId, "rule-x", PERIOD, 100, 2000);
        assertThat(granted).isEqualTo(100);
        assertThat(capUsageRepository.usedSoFar(userId, "rule-x", PERIOD)).isEqualTo(100);
    }

    @Test
    void grantsExactlyWhatFitsWhenRequestLandsExactlyAtTheCap() {
        UUID userId = UUID.randomUUID();
        capUsageRepository.tryConsume(userId, "rule-x", PERIOD, 1900, 2000);

        long granted = capUsageRepository.tryConsume(userId, "rule-x", PERIOD, 100, 2000); // exactly fills remaining room

        assertThat(granted).isEqualTo(100);
        assertThat(capUsageRepository.usedSoFar(userId, "rule-x", PERIOD)).isEqualTo(2000);
    }

    @Test
    void grantsNothingOnceCapIsFullyUsed() {
        UUID userId = UUID.randomUUID();
        capUsageRepository.tryConsume(userId, "rule-x", PERIOD, 2000, 2000); // exhaust it

        long granted = capUsageRepository.tryConsume(userId, "rule-x", PERIOD, 50, 2000);

        assertThat(granted).isZero();
        assertThat(capUsageRepository.usedSoFar(userId, "rule-x", PERIOD)).isEqualTo(2000); // unchanged
    }

    @Test
    void grantsPartialAmountWhenRequestExceedsRemainingRoom() {
        UUID userId = UUID.randomUUID();
        capUsageRepository.tryConsume(userId, "rule-x", PERIOD, 1950, 2000); // 50 remaining

        long granted = capUsageRepository.tryConsume(userId, "rule-x", PERIOD, 200, 2000); // asks for 200, only 50 left

        assertThat(granted).isEqualTo(50);
        assertThat(capUsageRepository.usedSoFar(userId, "rule-x", PERIOD)).isEqualTo(2000);
    }

    @Test
    void differentPeriodsAreIndependentBuckets() {
        UUID userId = UUID.randomUUID();
        capUsageRepository.tryConsume(userId, "rule-x", "2026-05", 2000, 2000); // exhaust May

        long granted = capUsageRepository.tryConsume(userId, "rule-x", "2026-06", 500, 2000); // June is fresh

        assertThat(granted).isEqualTo(500);
    }

    /** Same style as S5/S6's wallet-lock proofs: many threads racing a small cap, total granted must never exceed it. */
    @Test
    void concurrentCapConsumptionNeverExceedsMax() throws Exception {
        UUID userId = UUID.randomUUID();
        int attempts = 100;
        long maxCoins = 50;

        ExecutorService pool = Executors.newFixedThreadPool(attempts);
        CyclicBarrier barrier = new CyclicBarrier(attempts);
        AtomicLong totalGranted = new AtomicLong();
        List<Future<?>> futures = new java.util.ArrayList<>();

        for (int i = 0; i < attempts; i++) {
            futures.add(pool.submit(() -> {
                try {
                    barrier.await();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
                long granted = capUsageRepository.tryConsume(userId, "rule-concurrent", PERIOD, 1, maxCoins);
                totalGranted.addAndGet(granted);
            }));
        }
        for (Future<?> f : futures) {
            f.get();
        }
        pool.shutdown();

        assertThat(totalGranted.get()).isEqualTo(maxCoins); // exactly 50 of the 100 attempts got their 1 coin
        assertThat(capUsageRepository.usedSoFar(userId, "rule-concurrent", PERIOD)).isEqualTo(maxCoins);
    }

    @Test
    void ruleEngineAppliesCapAcrossMultipleEvaluationsForTheSameUser() {
        UUID userId = UUID.randomUUID();
        RewardRule cappedRule = new RewardRule(
                "capped-flat", 1, 100, Stacking.EXCLUSIVE,
                List.of(), new RewardAction.FlatCoins(300), new Cap("MONTH", 500),
                Instant.parse("2026-01-01T00:00:00Z"), null);
        RuleEngine engine = new RuleEngine(() -> List.of(cappedRule), capUsageRepository, CLOCK);
        TxnContext ctx = new TxnContext("DINING", 5_000, "5812");

        var first = engine.evaluate(ctx, userId);   // 300 of 500
        var second = engine.evaluate(ctx, userId);  // wants 300 more, only 200 room left -> partial grant
        var third = engine.evaluate(ctx, userId);   // cap fully used -> zero

        assertThat(first.totalCoins()).isEqualTo(300);
        assertThat(second.totalCoins()).isEqualTo(200);
        assertThat(third.totalCoins()).isZero();
    }
}
