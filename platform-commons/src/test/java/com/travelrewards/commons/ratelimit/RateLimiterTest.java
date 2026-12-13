package com.travelrewards.commons.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** The token bucket against a real Redis (S25): burst, refill, isolation, atomicity, clock skew, Redis down. */
@Testcontainers
class RateLimiterTest {

    @Container
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    static final AtomicReference<Instant> NOW = new AtomicReference<>(Instant.parse("2026-06-01T00:00:00Z"));
    static final Clock CLOCK = new Clock() {
        @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return NOW.get(); }
    };
    static LettuceConnectionFactory factory;
    static RateLimiter limiter;
    final Limit fivePerSecondBurstFive = new Limit(5, 1.0);

    @BeforeAll
    static void connect() {
        factory = new LettuceConnectionFactory(new RedisStandaloneConfiguration(redis.getHost(), redis.getMappedPort(6379)));
        factory.afterPropertiesSet();
        factory.start();
        limiter = new RateLimiter(new StringRedisTemplate(factory), CLOCK, new SimpleMeterRegistry());
    }

    @AfterAll
    static void close() {
        factory.destroy();
    }

    @BeforeEach
    void resetClock() {
        NOW.set(Instant.parse("2026-06-01T00:00:00Z"));
    }

    static String key() {
        return "test:" + UUID.randomUUID();
    }

    @Test
    void aBurstUpToCapacityPassesThenTheNextWaitsForOneRefill() {
        String key = key();
        for (int i = 0; i < 5; i++) {
            assertThat(limiter.tryAcquire("t", key, fivePerSecondBurstFive, true).allowed()).isTrue();
        }
        RateLimiter.Decision sixth = limiter.tryAcquire("t", key, fivePerSecondBurstFive, true);
        assertThat(sixth.allowed()).isFalse();
        assertThat(sixth.retryAfter()).isEqualTo(Duration.ofSeconds(1));
        assertThat(sixth.degraded()).isFalse();

        NOW.set(NOW.get().plusMillis(999));
        assertThat(limiter.tryAcquire("t", key, fivePerSecondBurstFive, true).allowed()).as("not yet").isFalse();
        NOW.set(NOW.get().plusMillis(1));
        assertThat(limiter.tryAcquire("t", key, fivePerSecondBurstFive, true).allowed()).as("one token refilled").isTrue();
    }

    @Test
    void bucketsAreIndependentPerKey() {
        String alice = key();
        String bob = key();
        for (int i = 0; i < 5; i++) {
            limiter.tryAcquire("t", alice, fivePerSecondBurstFive, true);
        }
        assertThat(limiter.tryAcquire("t", alice, fivePerSecondBurstFive, true).allowed()).isFalse();
        assertThat(limiter.tryAcquire("t", bob, fivePerSecondBurstFive, true).allowed()).isTrue();
    }

    @Test
    void anIdleBucketRefillsOnlyUpToItsCapacity() {
        String key = key();
        limiter.tryAcquire("t", key, fivePerSecondBurstFive, true);
        NOW.set(NOW.get().plus(Duration.ofHours(1)));
        int allowed = 0;
        for (int i = 0; i < 20; i++) {
            allowed += limiter.tryAcquire("t", key, fivePerSecondBurstFive, true).allowed() ? 1 : 0;
        }
        assertThat(allowed).isEqualTo(5);
    }

    @Test
    void aCallerWhoseClockIsBehindCannotMintTokens() {
        String key = key();
        for (int i = 0; i < 5; i++) {
            limiter.tryAcquire("t", key, fivePerSecondBurstFive, true);
        }
        NOW.set(NOW.get().minus(Duration.ofMinutes(5))); // another instance with a slow clock
        assertThat(limiter.tryAcquire("t", key, fivePerSecondBurstFive, true).allowed()).isFalse();
    }

    /**
     * 50 threads take from one bucket of 10 at the same moment: exactly 10 win. Break-it: doing the
     * read-refill-take in Java (HMGET, compute, HSET) instead of one Lua script let more than 10 through.
     */
    @Test
    void concurrentCallersCannotOverdrawABucket() throws Exception {
        String key = key();
        Limit tenNoRefill = new Limit(10, 0.0001);
        int threads = 50;
        CyclicBarrier barrier = new CyclicBarrier(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                results.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return limiter.tryAcquire("t", key, tenNoRefill, true).allowed();
                }));
            }
            int allowed = 0;
            for (Future<Boolean> f : results) {
                allowed += f.get(30, TimeUnit.SECONDS) ? 1 : 0;
            }
            assertThat(allowed).isEqualTo(10);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void withRedisDownTheRulesPolicyDecidesAndTheDecisionIsMarkedDegraded() {
        LettuceConnectionFactory dead = new LettuceConnectionFactory(new RedisStandaloneConfiguration("localhost", 1));
        dead.afterPropertiesSet();
        dead.start();
        try {
            RateLimiter broken = new RateLimiter(new StringRedisTemplate(dead), CLOCK, new SimpleMeterRegistry());
            RateLimiter.Decision open = broken.tryAcquire("t", key(), fivePerSecondBurstFive, true);
            RateLimiter.Decision closed = broken.tryAcquire("t", key(), fivePerSecondBurstFive, false);
            assertThat(open.allowed()).isTrue();
            assertThat(open.degraded()).isTrue();
            assertThat(closed.allowed()).isFalse();
            assertThat(closed.degraded()).isTrue();
        } finally {
            dead.destroy();
        }
    }
}
