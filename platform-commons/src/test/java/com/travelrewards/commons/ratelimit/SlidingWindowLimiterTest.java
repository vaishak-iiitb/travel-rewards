package com.travelrewards.commons.ratelimit;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The weighted sliding-window log against a real Redis (S27): distinct counts, sums, idempotency, sliding, atomicity. */
@Testcontainers
class SlidingWindowLimiterTest {

    @Container
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    static final AtomicReference<Instant> NOW = new AtomicReference<>(Instant.parse("2026-06-01T00:00:00Z"));
    static final Clock CLOCK = new Clock() {
        @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return NOW.get(); }
    };
    static final Duration DAY = Duration.ofHours(24);
    static LettuceConnectionFactory factory;
    static SlidingWindowLimiter limiter;

    @BeforeAll
    static void connect() {
        factory = new LettuceConnectionFactory(new RedisStandaloneConfiguration(redis.getHost(), redis.getMappedPort(6379)));
        factory.afterPropertiesSet();
        factory.start();
        limiter = new SlidingWindowLimiter(new StringRedisTemplate(factory), CLOCK, new SimpleMeterRegistry());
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

    SlidingWindowLimiter.Decision card(String key, String card) {
        return limiter.tryRecord("t", key, card, 1, 3, DAY, true);
    }

    @Test
    void countsDistinctMembersAndAMemberSeenAgainIsFree() {
        String key = key();
        assertThat(card(key, "a").allowed()).isTrue();
        assertThat(card(key, "b").allowed()).isTrue();
        assertThat(card(key, "c").allowed()).isTrue();
        for (String again : List.of("a", "b", "c", "a")) {
            SlidingWindowLimiter.Decision d = card(key, again);
            assertThat(d.allowed()).as("card %s again", again).isTrue();
            assertThat(d.used()).isEqualTo(3);
        }
        SlidingWindowLimiter.Decision fourth = card(key, "d");
        assertThat(fourth.allowed()).isFalse();
        assertThat(fourth.neverFits()).isFalse();
        assertThat(fourth.retryAfter()).contains(DAY);
    }

    @Test
    void theWindowSlidesFromEachMembersLatestUse() {
        String key = key();
        card(key, "a");
        NOW.set(NOW.get().plus(Duration.ofHours(1)));
        card(key, "b");
        card(key, "c");
        NOW.set(NOW.get().plus(Duration.ofHours(22)));
        card(key, "a"); // used again at 23 h: stays in the window until 47 h
        SlidingWindowLimiter.Decision d = card(key, "d");
        assertThat(d.allowed()).isFalse();
        assertThat(d.retryAfter()).as("b and c leave at 25 h, two hours from now").contains(Duration.ofHours(2));

        NOW.set(NOW.get().plus(Duration.ofHours(2)).minusMillis(1));
        assertThat(card(key, "d").allowed()).as("1 ms early").isFalse();
        NOW.set(NOW.get().plusMillis(1));
        assertThat(card(key, "d").allowed()).as("b and c have left").isTrue();
        assertThat(card(key, "e").allowed()).isTrue();
        assertThat(card(key, "f").allowed()).as("a, d, e in the window").isFalse();
    }

    @Test
    void capsARollingSumAndRetryAfterIsWhenEnoughWeightHasLeft() {
        String key = key();
        long cap = 100_000;
        assertThat(limiter.tryRecord("t", key, "b1", 40_000, cap, DAY, true).allowed()).isTrue();
        NOW.set(NOW.get().plus(Duration.ofHours(1)));
        assertThat(limiter.tryRecord("t", key, "b2", 50_000, cap, DAY, true).allowed()).isTrue();
        NOW.set(NOW.get().plus(Duration.ofHours(1)));

        SlidingWindowLimiter.Decision small = limiter.tryRecord("t", key, "b3", 10_000, cap, DAY, true);
        assertThat(small.allowed()).as("exactly at the cap").isTrue();
        assertThat(small.used()).isEqualTo(100_000);

        SlidingWindowLimiter.Decision big = limiter.tryRecord("t", key, "b4", 60_000, cap, DAY, true);
        assertThat(big.allowed()).isFalse();
        // needs 60k freed: b1 (40k, leaves at 24 h) is not enough, b1+b2 (90k, b2 leaves at 25 h) is
        assertThat(big.retryAfter()).contains(Duration.ofHours(23));
        assertThat(big.used()).isEqualTo(100_000);

        assertThat(limiter.tryRecord("t", key, "b2", 50_000, cap, DAY, true).allowed())
                .as("a retry of a recorded member never adds its weight twice").isTrue();
    }

    @Test
    void aMemberHeavierThanTheLimitCanNeverFit() {
        SlidingWindowLimiter.Decision d = limiter.tryRecord("t", key(), "huge", 101, 100, DAY, true);
        assertThat(d.allowed()).isFalse();
        assertThat(d.neverFits()).isTrue();
        assertThat(d.retryAfter()).isEmpty();
    }

    @Test
    void aCallerWhoseClockIsBehindCannotPullAMemberBackOutOfTheWindow() {
        String key = key();
        card(key, "a");
        card(key, "b");
        card(key, "c");
        NOW.set(NOW.get().minus(Duration.ofHours(2))); // another instance, slow clock
        assertThat(card(key, "a").allowed()).isTrue();
        NOW.set(Instant.parse("2026-06-01T00:00:00Z").plus(DAY).minusMillis(1));
        assertThat(card(key, "d").allowed()).as("a, b, c were all last seen at 0 h, not moved back").isFalse();
    }

    @Test
    void rejectsNonsenseArguments() {
        assertThatThrownBy(() -> limiter.tryRecord("t", key(), "m", 0, 10, DAY, true)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> limiter.tryRecord("t", key(), " ", 1, 10, DAY, true)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> limiter.tryRecord("t", key(), "m", 1, 10, Duration.ZERO, true)).isInstanceOf(IllegalArgumentException.class);
    }

    /**
     * 40 threads record 40 different cards at the same moment against a limit of 3: exactly 3 win.
     * Break-it: with the script's limit check removed (always add), all 40 were allowed.
     */
    @Test
    void concurrentCallersCannotExceedTheLimit() throws Exception {
        String key = key();
        int threads = 40;
        CyclicBarrier barrier = new CyclicBarrier(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                String member = "card-" + i;
                results.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return card(key, member).allowed();
                }));
            }
            int allowed = 0;
            for (Future<Boolean> f : results) {
                allowed += f.get(30, TimeUnit.SECONDS) ? 1 : 0;
            }
            assertThat(allowed).isEqualTo(3);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void withRedisDownThePolicyDecidesAndTheDecisionIsMarkedDegraded() {
        LettuceConnectionFactory dead = new LettuceConnectionFactory(new RedisStandaloneConfiguration("localhost", 1));
        dead.afterPropertiesSet();
        dead.start();
        try {
            SlidingWindowLimiter broken = new SlidingWindowLimiter(new StringRedisTemplate(dead), CLOCK, new SimpleMeterRegistry());
            SlidingWindowLimiter.Decision open = broken.tryRecord("t", key(), "m", 1, 3, DAY, true);
            SlidingWindowLimiter.Decision closed = broken.tryRecord("t", key(), "m", 1, 3, DAY, false);
            assertThat(open.allowed()).isTrue();
            assertThat(open.degraded()).isTrue();
            assertThat(closed.allowed()).isFalse();
            assertThat(closed.degraded()).isTrue();
        } finally {
            dead.destroy();
        }
    }
}
