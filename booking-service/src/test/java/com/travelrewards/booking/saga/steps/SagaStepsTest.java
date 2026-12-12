package com.travelrewards.booking.saga.steps;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.travelrewards.booking.clients.PaymentClient;
import com.travelrewards.booking.clients.RemoteResult;
import com.travelrewards.booking.clients.RewardsClient;
import com.travelrewards.booking.flights.FareTemplate;
import com.travelrewards.booking.flights.FlightSeeder;
import com.travelrewards.booking.inventory.FareBucketRepository;
import com.travelrewards.booking.inventory.HoldRepository;
import com.travelrewards.booking.inventory.HoldService;
import com.travelrewards.booking.inventory.InventoryInvariant;
import com.travelrewards.booking.saga.BookingStep;
import com.travelrewards.booking.saga.SagaBackoff;
import com.travelrewards.booking.saga.SagaContext;
import com.travelrewards.booking.saga.SagaOrchestrator;
import com.travelrewards.booking.saga.SagaRepository;
import com.travelrewards.booking.saga.SagaState;
import com.travelrewards.booking.saga.SagaStep;
import com.travelrewards.booking.saga.StepResult;
import com.travelrewards.booking.testsupport.MutableClock;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Steps S1-S5 (hold, coins, payment, ticket) for real against Postgres, with in-memory stand-ins for
 * rewards and payment that behave like them (idempotent per ref, tombstones, declines). The HTTP
 * adapters are covered by ResilientClientsTest; post-pivot steps are pass-throughs until S22.
 */
@Testcontainers
class SagaStepsTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    static final int POOL = 20;
    static final Instant START = Instant.parse("2026-06-10T00:00:00Z");
    static final MutableClock CLOCK = new MutableClock(START);
    static HikariDataSource dataSource;
    static JdbcClient jdbc;
    static HoldService holds;
    static SagaRepository sagas;
    static InventoryInvariant invariant;
    static List<UUID> qBuckets;

    // ------------------------------------------------------------------ fakes of the other services

    /** Rewards as the saga sees it: reservations by booking_ref, balances, tombstones. */
    static final class FakeRewards implements RewardsClient {
        final Map<UUID, Long> balance = new ConcurrentHashMap<>();
        final Map<String, String> reservations = new ConcurrentHashMap<>(); // ref -> RESERVED/RELEASED/COMMITTED
        final Set<String> tombstones = ConcurrentHashMap.newKeySet();
        final List<String> calls = Collections.synchronizedList(new ArrayList<>());

        @Override
        public RemoteResult<Reservation> reserve(UUID userId, long coins, String ref, int ttl, String key) {
            calls.add("reserve " + ref);
            if (tombstones.contains(ref)) {
                return new RemoteResult.Rejected<>(409, "BOOKING_REF_RELEASED", "released");
            }
            if (!reservations.containsKey(ref)) {
                if (balance.getOrDefault(userId, 1_000_000L) < coins) {
                    return new RemoteResult.Rejected<>(409, "INSUFFICIENT_BALANCE", "not enough");
                }
                reservations.put(ref, "RESERVED");
            }
            return new RemoteResult.Ok<>(new Reservation(UUID.nameUUIDFromBytes(ref.getBytes()), reservations.get(ref), coins));
        }

        @Override
        public RemoteResult<Reservation> commit(UUID reservationId, String key) {
            throw new UnsupportedOperationException("S22");
        }

        @Override
        public RemoteResult<Release> releaseByBookingRef(String ref, String key) {
            calls.add("release " + ref);
            String state = reservations.get(ref);
            if (state == null) {
                tombstones.add(ref);
                return new RemoteResult.Ok<>(new Release("NOTHING_TO_RELEASE"));
            }
            if ("RESERVED".equals(state)) {
                reservations.put(ref, "RELEASED");
                return new RemoteResult.Ok<>(new Release("RELEASED"));
            }
            return new RemoteResult.Ok<>(new Release("ALREADY_RELEASED"));
        }
    }

    /** The payment simulator as the saga sees it: one payment per merchant_ref, tok_decline_* declines, void tombstones. */
    static final class FakePayments implements PaymentClient {
        final Map<String, String> payments = new ConcurrentHashMap<>();
        final Set<String> tombstones = ConcurrentHashMap.newKeySet();
        final List<String> calls = Collections.synchronizedList(new ArrayList<>());
        final Deque<RemoteResult<Payment>> scriptAuthorize = new ArrayDeque<>();

        @Override
        public RemoteResult<Payment> authorize(String ref, long amount, String token, String key) {
            calls.add("authorize " + ref);
            synchronized (scriptAuthorize) {
                if (!scriptAuthorize.isEmpty()) {
                    return scriptAuthorize.poll();
                }
            }
            if (tombstones.contains(ref)) {
                return new RemoteResult.Rejected<>(409, "REFERENCE_VOIDED", "voided");
            }
            if (token.startsWith("tok_decline_")) {
                payments.put(ref, "DECLINED");
                return new RemoteResult.Ok<>(new Payment(UUID.nameUUIDFromBytes(ref.getBytes()), "DECLINED",
                        token.substring("tok_decline_".length())));
            }
            payments.putIfAbsent(ref, "AUTHORIZED");
            return new RemoteResult.Ok<>(new Payment(UUID.nameUUIDFromBytes(ref.getBytes()), payments.get(ref), null));
        }

        @Override
        public RemoteResult<Payment> capture(UUID paymentId, String key) {
            throw new UnsupportedOperationException("S22");
        }

        @Override
        public RemoteResult<Voided> voidByReference(String ref, String key) {
            calls.add("void " + ref);
            String state = payments.get(ref);
            if ("AUTHORIZED".equals(state)) {
                payments.put(ref, "VOIDED");
                return new RemoteResult.Ok<>(new Voided("VOIDED"));
            }
            if (state == null) {
                tombstones.add(ref);
            }
            return new RemoteResult.Ok<>(new Voided("VOIDED".equals(state) ? "ALREADY_VOIDED" : "NOTHING_TO_VOID"));
        }
    }

    static SagaStep passThrough(BookingStep id) {
        return new SagaStep() {
            @Override public BookingStep id() { return id; }
            @Override public StepResult execute(SagaContext ctx) { return StepResult.done(); }
        };
    }

    FakeRewards rewards;
    FakePayments payments;
    Supplier<String> pnrs;
    SagaOrchestrator orchestrator;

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
        new FlightSeeder(jdbc, dataSource, CLOCK, ZoneId.of("Asia/Kolkata"), FareTemplate.DEFAULT).seed(LocalDate.of(2026, 6, 15), 3);
        holds = new HoldService(new HoldRepository(jdbc), new FareBucketRepository(jdbc), CLOCK,
                Duration.ofMinutes(10), Duration.ofMinutes(15), dataSource);
        sagas = new SagaRepository(jdbc, new ObjectMapper());
        invariant = new InventoryInvariant(jdbc);
        qBuckets = new ArrayList<>(jdbc.sql("SELECT id FROM fare_buckets WHERE fare_class = 'Q' ORDER BY id").query(UUID.class).list());
    }

    @AfterAll
    static void close() {
        dataSource.close();
    }

    @BeforeEach
    void fresh() {
        CLOCK.set(START);
        rewards = new FakeRewards();
        payments = new FakePayments();
        pnrs = new PnrGenerator();
        orchestrator = orchestrator();
    }

    SagaOrchestrator orchestrator() {
        List<SagaStep> steps = List.of(
                new HoldInventoryStep(holds),
                new ReserveCoinsStep(rewards),
                new AuthorizePaymentStep(payments, holds, Duration.ofMinutes(5)),
                new IssueTicketStep(jdbc, holds, () -> pnrs.get(), CLOCK, dataSource),
                passThrough(BookingStep.COMMIT_COINS),
                passThrough(BookingStep.CAPTURE_PAYMENT));
        return new SagaOrchestrator(sagas, steps, new SagaBackoff(Duration.ofSeconds(1), Duration.ofMinutes(1), () -> 0L),
                CLOCK, dataSource, Duration.ofSeconds(30), 3, new SimpleMeterRegistry());
    }

    // ------------------------------------------------------------------ forward

    @Test
    void theHappyPathHoldsReservesAuthorizesAndTickets() {
        Booking b = newBooking(2, 100, "tok_visa");
        assertThat(orchestrator.runUntilWaiting(b.saga, 20)).isEqualTo(SagaState.CONFIRMED);

        assertThat(holdStatus(b)).isEqualTo("CONFIRMED");
        assertThat(seats(b.bucket)).isEqualTo(28);
        assertThat(rewards.reservations).containsEntry(b.id.toString(), "RESERVED"); // committed in S22
        assertThat(payments.payments).containsEntry(b.id.toString(), "AUTHORIZED");  // captured in S22
        String pnr = pnr(b);
        assertThat(pnr).matches("[0-9A-HJKMNP-TV-Z]{6}");
        assertThat(tickets(b)).hasSize(2).allMatch(t -> t.matches("999\\d{10}"));
        assertThat(sagas.find(b.saga).orElseThrow().context()).containsKeys("hold_id", "reservation_id", "payment_id", "pnr");
        assertThat(invariant.violations()).isEmpty();
    }

    @Test
    void anAllCoinsBookingNeverTouchesPayment() {
        Booking b = newBooking(1, ALL_COINS, null); // cash 0
        assertThat(orchestrator.runUntilWaiting(b.saga, 20)).isEqualTo(SagaState.CONFIRMED);
        assertThat(payments.calls).isEmpty();
        assertThat(tickets(b)).hasSize(1);
    }

    @Test
    void ticketingTwiceGivesTheSameTicketsAndPnr() {
        Booking b = newBooking(2, 0, "tok_visa");
        for (int i = 0; i < 3; i++) {
            orchestrator.advance(b.saga); // hold, coins (skipped), authorize
        }
        IssueTicketStep step = new IssueTicketStep(jdbc, holds, new PnrGenerator(), CLOCK, dataSource);
        SagaContext ctx = new SagaContext(b.saga, b.id, 1, sagas.find(b.saga).orElseThrow().context());
        StepResult first = step.execute(ctx);
        StepResult second = step.execute(ctx);
        assertThat(second).isEqualTo(first);
        assertThat(tickets(b)).hasSize(2);
    }

    // ------------------------------------------------------------------ failure before the pivot

    @Test
    void aDeclinedPaymentReleasesTheCoinsAndTheSeats() {
        Booking b = newBooking(2, 100, "tok_decline_insufficient_funds");
        assertThat(orchestrator.runUntilWaiting(b.saga, 20)).isEqualTo(SagaState.COMPENSATED);

        assertThat(bookingStatus(b)).isEqualTo("FAILED");
        assertThat(failureReason(b)).isEqualTo("PAYMENT_DECLINED: insufficient_funds");
        assertThat(rewards.reservations).containsEntry(b.id.toString(), "RELEASED");
        assertThat(payments.calls).containsExactly("authorize " + b.id).as("a decline is not voided");
        assertThat(holdStatus(b)).isEqualTo("RELEASED");
        assertThat(seats(b.bucket)).isEqualTo(30);
        assertThat(tickets(b)).isEmpty();
        assertThat(invariant.violations()).isEmpty();
    }

    @Test
    void tooFewCoinsReleasesTheSeatsAndNeverCharges() {
        Booking b = newBooking(1, 100, "tok_visa");
        rewards.balance.put(b.user, 99L);
        assertThat(orchestrator.runUntilWaiting(b.saga, 20)).isEqualTo(SagaState.COMPENSATED);
        assertThat(failureReason(b)).isEqualTo("INSUFFICIENT_COINS");
        assertThat(payments.calls).isEmpty();
        assertThat(rewards.calls).containsExactly("reserve " + b.id).as("nothing reserved, nothing to release");
        assertThat(seats(b.bucket)).isEqualTo(30);
    }

    @Test
    void aSoldOutFareFailsBeforeAnyRemoteCall() {
        Booking b = newBooking(2, 100, "tok_visa");
        jdbc.sql("UPDATE fare_buckets SET seats_available = 1 WHERE id = :id").param("id", b.bucket).update();
        assertThat(orchestrator.runUntilWaiting(b.saga, 20)).isEqualTo(SagaState.COMPENSATED);
        assertThat(failureReason(b)).isEqualTo("SOLD_OUT");
        assertThat(rewards.calls).isEmpty();
        assertThat(payments.calls).isEmpty();
        jdbc.sql("UPDATE fare_buckets SET seats_available = 30 WHERE id = :id").param("id", b.bucket).update();
    }

    @Test
    void whenAuthorizeKeepsTimingOutThePaymentIsVoidedByReferenceAndALateOneIsRefused() {
        Booking b = newBooking(1, 100, "tok_visa");
        for (int i = 0; i < 3; i++) {
            payments.scriptAuthorize.add(new RemoteResult.Unavailable<>("read timeout", true));
        }
        for (int i = 0; i < 4; i++) {
            orchestrator.runUntilWaiting(b.saga, 20);
            CLOCK.advance(Duration.ofSeconds(10));
        }
        assertThat(sagas.find(b.saga).orElseThrow().state()).isEqualTo(SagaState.COMPENSATED);
        assertThat(payments.calls).containsExactly("authorize " + b.id, "authorize " + b.id, "authorize " + b.id, "void " + b.id);
        assertThat(payments.tombstones).contains(b.id.toString());
        assertThat(rewards.reservations).containsEntry(b.id.toString(), "RELEASED");
        assertThat(payments.authorize(b.id.toString(), 1, "tok_visa", "late"))
                .as("the delayed original arrives after the saga gave up").isInstanceOf(RemoteResult.Rejected.class);
        assertThat(seats(b.bucket)).isEqualTo(30);
    }

    // ------------------------------------------------------------------ the pivot vs the hold's expiry

    @Test
    void aHoldSweptBeforeThePivotMeansVoidAndRelease() {
        Booking b = newBooking(2, 100, "tok_visa");
        for (int i = 0; i < 3; i++) {
            orchestrator.advance(b.saga);
        }
        assertThat(sagas.find(b.saga).orElseThrow().state()).isEqualTo(SagaState.PAYMENT_AUTHORIZED);
        CLOCK.advance(Duration.ofMinutes(16)); // past the 15-minute hard cap
        holds.expireDue(100);
        assertThat(holdStatus(b)).isEqualTo("EXPIRED");

        assertThat(orchestrator.runUntilWaiting(b.saga, 20)).isEqualTo(SagaState.COMPENSATED);
        assertThat(failureReason(b)).isEqualTo("HOLD_EXPIRED");
        assertThat(payments.payments).containsEntry(b.id.toString(), "VOIDED");
        assertThat(rewards.reservations).containsEntry(b.id.toString(), "RELEASED");
        assertThat(tickets(b)).isEmpty();
        assertThat(pnr(b)).isNull();
        assertThat(seats(b.bucket)).isEqualTo(30);
        assertThat(invariant.violations()).isEmpty();
    }

    @Test
    void aHoldPastItsTtlButNotYetSweptCannotBeTicketedEither() {
        Booking b = newBooking(1, 0, "tok_visa");
        for (int i = 0; i < 3; i++) {
            orchestrator.advance(b.saga);
        }
        CLOCK.advance(Duration.ofMinutes(16));
        assertThat(holdStatus(b)).isEqualTo("ACTIVE");
        assertThat(orchestrator.runUntilWaiting(b.saga, 20)).isEqualTo(SagaState.COMPENSATED);
        assertThat(failureReason(b)).isEqualTo("HOLD_EXPIRED");
        assertThat(holdStatus(b)).as("compensation released it").isEqualTo("RELEASED");
        assertThat(seats(b.bucket)).isEqualTo(30);
    }

    // ------------------------------------------------------------------ PNRs under concurrency

    /**
     * Twenty bookings reach the pivot together and every one first draws the same PNR. One wins; the
     * rest collide, roll back only their savepoint and draw again. Break-it: without the savepoint the
     * unique violation aborts the whole pivot transaction and 19 sagas are left un-ticketed.
     */
    @Test
    void concurrentPivotsCollideOnPnrsAndStillAllGetUniqueOnes() throws Exception {
        int n = POOL;
        List<Booking> bookings = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            Booking b = newBooking(1, 0, "tok_visa");
            for (int s = 0; s < 3; s++) {
                orchestrator.advance(b.saga);
            }
            bookings.add(b);
        }
        AtomicInteger draws = new AtomicInteger();
        AtomicInteger fresh = new AtomicInteger();
        ThreadLocal<Boolean> drewOnce = ThreadLocal.withInitial(() -> false);
        pnrs = () -> {
            draws.incrementAndGet();
            if (!drewOnce.get()) {
                drewOnce.set(true);
                return "SAME00";
            }
            return String.format("Z%05d", fresh.incrementAndGet());
        };
        CyclicBarrier barrier = new CyclicBarrier(n);
        ExecutorService pool = Executors.newFixedThreadPool(n);
        try {
            List<Future<SagaOrchestrator.Outcome>> futures = new ArrayList<>();
            for (Booking b : bookings) {
                futures.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return orchestrator.advance(b.saga);
                }));
            }
            for (Future<SagaOrchestrator.Outcome> f : futures) {
                assertThat(f.get(30, TimeUnit.SECONDS)).isEqualTo(SagaOrchestrator.Outcome.ADVANCED);
            }
        } finally {
            pool.shutdownNow();
        }
        Set<String> all = new HashSet<>();
        for (Booking b : bookings) {
            assertThat(sagas.find(b.saga).orElseThrow().state()).isEqualTo(SagaState.TICKETED);
            all.add(pnr(b));
        }
        assertThat(all).hasSize(n).contains("SAME00");
        assertThat(draws.get()).as("19 collisions, each retried once").isEqualTo(2 * n - 1);
    }

    // ------------------------------------------------------------------ helpers

    static final long ALL_COINS = -1;

    record Booking(UUID id, UUID saga, UUID user, UUID bucket) {}

    static synchronized UUID freshBucket() {
        return qBuckets.removeFirst();
    }

    Booking newBooking(int pax, long coins, String cardToken) {
        UUID bucket = freshBucket();
        long price = jdbc.sql("SELECT price_paise FROM fare_buckets WHERE id = :id").param("id", bucket).query(Long.class).single();
        long total = price * pax;
        if (coins == ALL_COINS) {
            coins = total / 100;
        }
        long cash = total - coins * 100;
        UUID id = UUID.randomUUID();
        UUID saga = UUID.randomUUID();
        UUID user = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO bookings (id, user_id, status, fare_bucket_id, passenger_count, total_paise, coins_used, cash_paise, idempotency_key)
                VALUES (:id, :user, 'PENDING', :bucket, :pax, :total, :coins, :cash, :key)""")
                .param("id", id).param("user", user).param("bucket", bucket).param("pax", pax).param("total", total)
                .param("coins", coins).param("cash", cash).param("key", UUID.randomUUID().toString()).update();
        for (int i = 1; i <= pax; i++) {
            jdbc.sql("""
                    INSERT INTO passengers (id, booking_id, seq, first_name, last_name, dob, gender)
                    VALUES (:id, :b, :seq, 'Asha', 'Rao', DATE '1990-01-01', 'F')""")
                    .param("id", UUID.randomUUID()).param("b", id).param("seq", i).update();
        }
        String ctx = "{\"user_id\":\"" + user + "\",\"fare_bucket_id\":\"" + bucket + "\",\"quantity\":" + pax
                + ",\"total_paise\":" + total + ",\"coins\":" + coins + ",\"cash_paise\":" + cash
                + (cardToken == null ? "" : ",\"card_token\":\"" + cardToken + "\"") + "}";
        jdbc.sql("""
                INSERT INTO saga_instances (id, booking_id, state, next_retry_at, context)
                VALUES (:id, :b, 'STARTED', :now, CAST(:ctx AS JSONB))""")
                .param("id", saga).param("b", id).param("now", Timestamp.from(CLOCK.instant())).param("ctx", ctx).update();
        return new Booking(id, saga, user, bucket);
    }

    String holdStatus(Booking b) {
        return jdbc.sql("SELECT status FROM holds WHERE booking_id = :b").param("b", b.id).query(String.class).single();
    }

    int seats(UUID bucket) {
        return jdbc.sql("SELECT seats_available FROM fare_buckets WHERE id = :id").param("id", bucket).query(Integer.class).single();
    }

    String pnr(Booking b) {
        return jdbc.sql("SELECT pnr FROM bookings WHERE id = :b").param("b", b.id).query((rs, i) -> rs.getString(1)).list().getFirst();
    }

    List<String> tickets(Booking b) {
        return jdbc.sql("SELECT ticket_no FROM tickets WHERE booking_id = :b").param("b", b.id).query(String.class).list();
    }

    String bookingStatus(Booking b) {
        return jdbc.sql("SELECT status FROM bookings WHERE id = :b").param("b", b.id).query(String.class).single();
    }

    String failureReason(Booking b) {
        return jdbc.sql("SELECT failure_reason FROM bookings WHERE id = :b").param("b", b.id).query(String.class).single();
    }
}
