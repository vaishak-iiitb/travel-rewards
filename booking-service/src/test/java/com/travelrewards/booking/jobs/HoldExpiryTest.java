package com.travelrewards.booking.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import com.travelrewards.booking.flights.FareTemplate;
import com.travelrewards.booking.flights.FlightSeeder;
import com.travelrewards.booking.inventory.FareBucketRepository;
import com.travelrewards.booking.inventory.Hold;
import com.travelrewards.booking.inventory.HoldRepository;
import com.travelrewards.booking.inventory.HoldService;
import com.travelrewards.booking.inventory.HoldStatus;
import com.travelrewards.booking.inventory.InventoryInvariant;
import com.travelrewards.booking.testsupport.MutableClock;
import com.travelrewards.commons.error.ConflictException;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** S17: the hold sweeper against real Postgres, real threads and a CyclicBarrier. */
@Testcontainers
class HoldExpiryTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    static final int POOL = 20;
    static final Duration TTL = Duration.ofMinutes(10);
    static final Instant START = Instant.parse("2026-06-10T00:00:00Z");
    static final MutableClock CLOCK = new MutableClock(START);
    static HikariDataSource dataSource;
    static JdbcClient jdbc;
    static FareBucketRepository buckets;
    static HoldRepository holdRepo;
    static HoldService holds;
    static InventoryInvariant invariant;
    static List<UUID> qBuckets;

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
        holdRepo = new HoldRepository(jdbc);
        holds = service(CLOCK);
        invariant = new InventoryInvariant(jdbc);
        qBuckets = new ArrayList<>(jdbc.sql("SELECT id FROM fare_buckets WHERE fare_class = 'Q' ORDER BY id")
                .query(UUID.class).list());
    }

    @AfterAll
    static void close() {
        dataSource.close();
    }

    @BeforeEach
    void reset() {
        // every test starts with no ACTIVE hold left behind by another one
        CLOCK.set(START.plus(Duration.ofDays(1)));
        new HoldSweeper(holds, 1000, 100, new SimpleMeterRegistry()).sweep();
        CLOCK.set(START);
    }

    static HoldService service(Clock clock) {
        return new HoldService(holdRepo, buckets, clock, TTL, Duration.ofMinutes(15), dataSource);
    }

    static synchronized UUID freshBucket() {
        return qBuckets.removeFirst();
    }

    static UUID booking(UUID bucketId) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO bookings (id, user_id, status, fare_bucket_id, passenger_count, total_paise, cash_paise, idempotency_key)
                VALUES (:id, :user, 'PENDING', :bucket, 1, 1000, 1000, :key)""")
                .param("id", id).param("user", UUID.randomUUID()).param("bucket", bucketId)
                .param("key", UUID.randomUUID().toString()).update();
        return id;
    }

    @Test
    void aDueHoldIsExpiredAndItsSeatsComeBackANotYetDueOneIsLeftAlone() {
        UUID bucket = freshBucket();
        int before = buckets.seatsAvailable(bucket);
        Hold early = holds.create(booking(bucket), bucket, 2);
        CLOCK.advance(Duration.ofMinutes(5));
        Hold late = holds.create(booking(bucket), bucket, 3);
        assertThat(buckets.seatsAvailable(bucket)).isEqualTo(before - 5);

        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        HoldSweeper sweeper = new HoldSweeper(holds, 100, 20, meters);
        CLOCK.set(START.plus(TTL).minusMillis(1));
        assertThat(sweeper.sweep()).as("nothing is due one millisecond early").isZero();

        CLOCK.set(START.plus(TTL));
        assertThat(sweeper.sweep()).isEqualTo(1);
        assertThat(holds.get(early.id()).status()).isEqualTo(HoldStatus.EXPIRED);
        assertThat(holds.get(late.id()).status()).isEqualTo(HoldStatus.ACTIVE);
        assertThat(buckets.seatsAvailable(bucket)).isEqualTo(before - 3);
        assertThat(sweeper.sweep()).as("a second run finds nothing").isZero();

        assertThat(holds.confirm(early.id())).as("an expired hold cannot be confirmed").isFalse();
        assertThat(meters.counter("booking.holds.swept").count()).isEqualTo(1.0);
        assertThat(invariant.violations()).isEmpty();
    }

    @Test
    void anExtendedHoldIsNotSweptAtItsOriginalExpiry() {
        UUID bucket = freshBucket();
        Hold hold = holds.create(booking(bucket), bucket, 1);
        CLOCK.advance(Duration.ofMinutes(9));
        assertThat(holds.extend(hold.id(), Duration.ofMinutes(5))).isPresent();
        CLOCK.set(START.plus(TTL).plusSeconds(30));
        HoldSweeper sweeper = new HoldSweeper(holds, 100, 20, new SimpleMeterRegistry());
        assertThat(sweeper.sweep()).isZero();
        CLOCK.set(START.plus(Duration.ofMinutes(14)));
        assertThat(sweeper.sweep()).isEqualTo(1);
        assertThat(invariant.violations()).isEmpty();
    }

    @Test
    void oneRunDrainsSeveralBatchesUpToItsLimit() {
        List<UUID> made = createHolds(250);
        CLOCK.advance(TTL);
        assertThat(new HoldSweeper(holds, 100, 2, new SimpleMeterRegistry()).sweep())
                .as("max 2 batches of 100").isEqualTo(200);
        assertThat(new HoldSweeper(holds, 100, 2, new SimpleMeterRegistry()).sweep()).isEqualTo(50);
        assertThat(made).allSatisfy(id -> assertThat(holds.get(id).status()).isEqualTo(HoldStatus.EXPIRED));
        assertThat(invariant.violations()).isEmpty();
    }

    /**
     * Break-it: dropping FOR UPDATE SKIP LOCKED and the outer {@code status = 'ACTIVE'} guard (a
     * plain "UPDATE ... WHERE id IN (SELECT due ids)") lets two sweepers both return the same hold
     * and both restore its seats.
     */
    @Test
    void concurrentSweepersNeverExpireOrRestoreTheSameHoldTwice() throws Exception {
        List<UUID> made = createHolds(600);
        Set<UUID> touched = new HashSet<>();
        made.forEach(id -> touched.add(holds.get(id).fareBucketId()));
        CLOCK.advance(TTL);

        int sweepers = 8;
        CyclicBarrier barrier = new CyclicBarrier(sweepers);
        ExecutorService pool = Executors.newFixedThreadPool(sweepers);
        List<Future<List<UUID>>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < sweepers; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await(30, TimeUnit.SECONDS);
                    List<UUID> mine = new ArrayList<>();
                    List<Hold> batch;
                    do {
                        batch = holds.expireDue(25);
                        batch.forEach(h -> mine.add(h.id()));
                    } while (!batch.isEmpty());
                    return mine;
                }));
            }
            List<UUID> all = new ArrayList<>();
            for (Future<List<UUID>> f : futures) {
                all.addAll(f.get(60, TimeUnit.SECONDS));
            }
            assertThat(all).as("every hold expired by exactly one sweeper").hasSize(600).doesNotHaveDuplicates()
                    .containsExactlyInAnyOrderElementsOf(made);
        } finally {
            pool.shutdownNow();
        }
        assertThat(invariant.violations()).isEmpty();
        for (UUID b : touched) {
            assertThat(buckets.seatsAvailable(b)).as("all seats back, none extra").isEqualTo(30);
        }
    }

    /**
     * The expiry-vs-confirm race, 1000 times. The confirming service's clock reads 1 ms before
     * expires_at and the sweeper's 1 ms after, so each alone would succeed (two instances whose
     * clocks differ, or a confirm that read "now" just before the TTL ran out). Both start at a
     * barrier; the row lock decides. Exactly one of CONFIRMED or EXPIRED, never both, never
     * neither, and the seats are counted exactly once.
     *
     * <p>Break-it: removing {@code status = 'ACTIVE'} from the confirm UPDATE lets a confirm that
     * waited on the sweeper's row lock overwrite EXPIRED with CONFIRMED after the seats were
     * restored: both outcomes happen and the invariant fails.
     */
    @Test
    void expiryVersusConfirmAlwaysResolvesToExactlyOneOutcome() throws Exception {
        Instant expiresAt = START.plus(TTL);
        HoldService confirmer = service(Clock.fixed(expiresAt.minusMillis(1), ZoneOffset.UTC));
        HoldService sweeperSide = service(Clock.fixed(expiresAt.plusMillis(1), ZoneOffset.UTC));
        HoldService creator = service(Clock.fixed(START, ZoneOffset.UTC));

        int iterations = 1000;
        int confirmed = 0;
        int expired = 0;
        UUID bucket = freshBucket();
        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < iterations; i++) {
                Hold hold;
                try {
                    hold = creator.create(booking(bucket), bucket, 1);
                } catch (ConflictException soldOut) {
                    bucket = freshBucket();
                    hold = creator.create(booking(bucket), bucket, 1);
                }
                UUID holdId = hold.id();
                Future<Boolean> confirm = pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return confirmer.confirm(holdId);
                });
                Future<List<Hold>> sweep = pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return sweeperSide.expireDue(100);
                });
                boolean didConfirm = confirm.get(10, TimeUnit.SECONDS);
                boolean didExpire = sweep.get(10, TimeUnit.SECONDS).stream().anyMatch(h -> h.id().equals(holdId));
                assertThat(didConfirm ^ didExpire).as("iteration %d: exactly one outcome", i).isTrue();
                assertThat(holds.get(holdId).status())
                        .isEqualTo(didConfirm ? HoldStatus.CONFIRMED : HoldStatus.EXPIRED);
                if (didConfirm) {
                    confirmed++;
                } else {
                    expired++;
                }
                if (i % 100 == 99) {
                    assertThat(invariant.violations()).as("after iteration %d", i).isEmpty();
                }
            }
        } finally {
            pool.shutdownNow();
        }
        System.out.printf("expiry-vs-confirm: %d confirmed, %d expired of %d%n", confirmed, expired, iterations);
        assertThat(confirmed + expired).isEqualTo(iterations);
        assertThat(invariant.violations()).isEmpty();
    }

    private List<UUID> createHolds(int n) {
        List<UUID> ids = new ArrayList<>();
        UUID bucket = freshBucket();
        while (ids.size() < n) {
            try {
                ids.add(holds.create(booking(bucket), bucket, 1).id());
            } catch (ConflictException soldOut) {
                bucket = freshBucket();
            }
        }
        return ids;
    }
}
