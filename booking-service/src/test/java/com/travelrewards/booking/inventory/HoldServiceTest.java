package com.travelrewards.booking.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.travelrewards.booking.flights.FareTemplate;
import com.travelrewards.booking.flights.FlightSeeder;
import com.travelrewards.booking.testsupport.MutableClock;
import com.travelrewards.commons.error.ConflictException;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Invariant 1 under real concurrency: Postgres, a 50-connection pool, CyclicBarrier(50). */
@Testcontainers
class HoldServiceTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    static final int POOL = 50;
    static final Instant START = Instant.parse("2026-06-10T00:00:00Z");
    static final MutableClock CLOCK = new MutableClock(START);
    static HikariDataSource dataSource;
    static JdbcClient jdbc;
    static HoldService holds;
    static FareBucketRepository buckets;
    static InventoryInvariant invariant;
    static List<UUID> qBuckets; // every seeded ECONOMY Q bucket (30 seats); each test takes its own

    @BeforeAll
    static void setUp() {
        Flyway.configure().dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration").load().migrate();
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(postgres.getJdbcUrl());
        config.setUsername(postgres.getUsername());
        config.setPassword(postgres.getPassword());
        config.setMaximumPoolSize(POOL);
        dataSource = new HikariDataSource(config);
        jdbc = JdbcClient.create(dataSource);
        new FlightSeeder(jdbc, dataSource, CLOCK, ZoneId.of("Asia/Kolkata"), FareTemplate.DEFAULT)
                .seed(LocalDate.of(2026, 6, 15), 7);
        buckets = new FareBucketRepository(jdbc);
        holds = new HoldService(new HoldRepository(jdbc), buckets, CLOCK, Duration.ofMinutes(10), Duration.ofMinutes(15), dataSource);
        invariant = new InventoryInvariant(jdbc);
        qBuckets = new ArrayList<>(jdbc.sql("SELECT id FROM fare_buckets WHERE fare_class = 'Q' ORDER BY id")
                .query(UUID.class).list());
    }

    @AfterAll
    static void close() {
        dataSource.close();
    }

    @BeforeEach
    void resetClock() {
        CLOCK.set(START);
    }

    static synchronized UUID freshBucket() {
        return qBuckets.removeFirst();
    }

    static UUID booking(UUID bucketId, int pax) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO bookings (id, user_id, status, fare_bucket_id, passenger_count, total_paise, cash_paise, idempotency_key)
                VALUES (:id, :user, 'PENDING', :bucket, :pax, 1000, 1000, :key)""")
                .param("id", id).param("user", UUID.randomUUID()).param("bucket", bucketId).param("pax", pax)
                .param("key", UUID.randomUUID().toString()).update();
        return id;
    }

    /**
     * Break-it: replacing the conditional UPDATE with read-then-write (SELECT seats, then SET seats =
     * value) lets concurrent holds overwrite each other's decrement: more than 30 succeed and the
     * invariant query reports the bucket. The CHECK cannot catch that, because no value is negative.
     */
    @Test
    void fiveHundredConcurrentHoldsOnThirtySeatsExactlyThirtyWin() throws Exception {
        UUID bucket = freshBucket();
        List<UUID> bookings = new ArrayList<>();
        for (int i = 0; i < 500; i++) {
            bookings.add(booking(bucket, 1));
        }
        AtomicInteger won = new AtomicInteger();
        AtomicInteger soldOut = new AtomicInteger();
        CyclicBarrier barrier = new CyclicBarrier(POOL);
        ExecutorService pool = Executors.newFixedThreadPool(POOL);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (UUID b : bookings) {
                futures.add(pool.submit(() -> {
                    barrier.await(30, TimeUnit.SECONDS);
                    try {
                        holds.create(b, bucket, 1);
                        won.incrementAndGet();
                    } catch (ConflictException e) {
                        assertThat(e.errorCode()).isEqualTo("SOLD_OUT");
                        soldOut.incrementAndGet();
                    }
                    return null;
                }));
            }
            for (Future<?> f : futures) {
                f.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(won.get()).isEqualTo(30);
        assertThat(soldOut.get()).isEqualTo(470);
        assertThat(buckets.seatsAvailable(bucket)).isZero();
        assertThat(jdbc.sql("SELECT COUNT(*)::int FROM holds WHERE fare_bucket_id = :b").param("b", bucket)
                .query(Integer.class).single()).as("sold-out attempts leave no hold row").isEqualTo(30);
        assertThat(invariant.violations()).isEmpty();
    }

    @Test
    void aRetriedHoldForTheSameBookingIsANoOp() throws Exception {
        UUID bucket = freshBucket();
        UUID b = booking(bucket, 2);
        Hold first = holds.create(b, bucket, 2);
        Hold again = holds.create(b, bucket, 2);
        assertThat(again.id()).isEqualTo(first.id());
        assertThat(buckets.seatsAvailable(bucket)).isEqualTo(28);
        assertThatThrownBy(() -> holds.create(b, bucket, 3))
                .isInstanceOf(ConflictException.class).hasMessageContaining("already holds");

        // the same booking retried concurrently: still one hold, one decrement
        UUID b2 = booking(bucket, 3);
        int threads = 10;
        CyclicBarrier barrier = new CyclicBarrier(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        Set<UUID> ids = new HashSet<>();
        try {
            List<Future<Hold>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return holds.create(b2, bucket, 3);
                }));
            }
            for (Future<Hold> f : futures) {
                ids.add(f.get(30, TimeUnit.SECONDS).id());
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(ids).hasSize(1);
        assertThat(buckets.seatsAvailable(bucket)).isEqualTo(25);
        assertThat(invariant.violations()).isEmpty();
    }

    @Test
    void confirmIsOneShotAndOnlyForALiveHold() {
        UUID bucket = freshBucket();
        Hold h = holds.create(booking(bucket, 1), bucket, 1);
        assertThat(holds.confirm(h.id())).isTrue();
        assertThat(holds.confirm(h.id())).isFalse();
        assertThat(holds.release(h.id())).as("a confirmed seat is sold, not released").isFalse();
        assertThat(buckets.seatsAvailable(bucket)).isEqualTo(29);
        assertThat(holds.get(h.id()).status()).isEqualTo(HoldStatus.CONFIRMED);
    }

    @Test
    void releaseGivesTheSeatsBackOnce() {
        UUID bucket = freshBucket();
        Hold h = holds.create(booking(bucket, 4), bucket, 4);
        assertThat(buckets.seatsAvailable(bucket)).isEqualTo(26);
        assertThat(holds.release(h.id())).isTrue();
        assertThat(holds.release(h.id())).isFalse();
        assertThat(buckets.seatsAvailable(bucket)).isEqualTo(30);
        assertThat(holds.confirm(h.id())).isFalse();
        assertThat(invariant.violations()).isEmpty();
    }

    @Test
    void aHoldPastItsTtlCannotBeConfirmedEvenBeforeTheSweeperRuns() {
        UUID bucket = freshBucket();
        Hold h = holds.create(booking(bucket, 2), bucket, 2);
        CLOCK.advance(Duration.ofMinutes(10));
        assertThat(holds.confirm(h.id())).isFalse();
        assertThat(invariant.violations()).as("still ACTIVE and still counted until swept").isEmpty();
        assertThat(buckets.seatsAvailable(bucket)).isEqualTo(28);
    }

    @Test
    void confirmOnASweptHoldUpdatesNothing() {
        UUID bucket = freshBucket();
        Hold h = holds.create(booking(bucket, 2), bucket, 2);
        CLOCK.advance(Duration.ofMinutes(11));
        List<Hold> swept = holds.expireDue(100);
        assertThat(swept).extracting(Hold::id).contains(h.id());
        assertThat(buckets.seatsAvailable(bucket)).isEqualTo(30);
        assertThat(holds.confirm(h.id())).isFalse();
        assertThat(holds.get(h.id()).status()).isEqualTo(HoldStatus.EXPIRED);
        assertThat(invariant.violations()).isEmpty();
    }

    @Test
    void extendStopsAtTheHardCapAndNeedsALiveHold() {
        UUID bucket = freshBucket();
        Hold h = holds.create(booking(bucket, 1), bucket, 1);
        assertThat(holds.extend(h.id(), Duration.ofMinutes(12))).contains(START.plus(Duration.ofMinutes(12)));
        assertThat(holds.extend(h.id(), Duration.ofHours(1))).as("capped").contains(START.plus(Duration.ofMinutes(15)));
        CLOCK.advance(Duration.ofMinutes(16));
        assertThat(holds.extend(h.id(), Duration.ofMinutes(5))).isEmpty();
    }

    /** Random concurrent mix of create/release/confirm on one bucket: the invariant holds at the end. */
    @Test
    void invariantHoldsAfterAConcurrentMix() throws Exception {
        UUID bucket = freshBucket();
        List<UUID> bookings = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            bookings.add(booking(bucket, 1));
        }
        CyclicBarrier barrier = new CyclicBarrier(POOL);
        ExecutorService pool = Executors.newFixedThreadPool(POOL);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < bookings.size(); i++) {
                UUID b = bookings.get(i);
                Random r = new Random(i);
                int qty = 1 + r.nextInt(4);
                int action = r.nextInt(3);
                futures.add(pool.submit(() -> {
                    barrier.await(30, TimeUnit.SECONDS);
                    try {
                        Hold h = holds.create(b, bucket, qty);
                        if (action == 1) {
                            holds.release(h.id());
                        } else if (action == 2) {
                            holds.confirm(h.id());
                        }
                    } catch (ConflictException soldOut) {
                        // fine: the bucket ran out
                    }
                    return null;
                }));
            }
            for (Future<?> f : futures) {
                f.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(buckets.seatsAvailable(bucket)).isGreaterThanOrEqualTo(0);
        assertThat(invariant.violations()).isEmpty();
    }
}
