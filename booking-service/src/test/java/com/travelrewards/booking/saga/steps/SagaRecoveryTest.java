package com.travelrewards.booking.saga.steps;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.travelrewards.booking.bookings.BookingCancellation;
import com.travelrewards.booking.bookings.BookingEvents;
import com.travelrewards.booking.clients.RemoteResult;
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
import com.travelrewards.booking.saga.SagaRunner;
import com.travelrewards.booking.saga.SagaState;
import com.travelrewards.booking.saga.SagaStep;
import com.travelrewards.booking.saga.StepResult;
import com.travelrewards.booking.testsupport.MutableClock;
import com.travelrewards.commons.error.ConflictException;
import com.travelrewards.commons.error.NotFoundException;
import com.travelrewards.commons.outbox.OutboxRepository;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * S22: the whole saga (all six real steps, in-memory rewards/payment) survives a worker dying at any
 * point, keeps retrying after the pivot, and emits one outcome event per booking.
 *
 * <p>A "crash" is an {@link Error} thrown around a step: the orchestrator catches only
 * RuntimeException, so the Error escapes {@code advance} after the claim committed and before the
 * record, exactly what a killed JVM leaves behind (the step's remote or local effect may or may not
 * have happened). Recovery is the {@link SagaRunner}, once the lease has run out.
 */
@Testcontainers
class SagaRecoveryTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    static final int POOL = 20;
    static final Duration LEASE = Duration.ofSeconds(30);
    static final Instant START = Instant.parse("2026-06-10T00:00:00Z");
    static final MutableClock CLOCK = new MutableClock(START);
    static HikariDataSource dataSource;
    static JdbcClient jdbc;
    static HoldService holds;
    static SagaRepository sagas;
    static InventoryInvariant invariant;
    static List<UUID> qBuckets;

    static final class Crash extends Error {
        Crash(String where) {
            super("simulated crash " + where, null, false, false);
        }
    }

    enum When { BEFORE_EFFECT, AFTER_EFFECT }

    /** Wraps a real step; when armed, dies once before or after the real step's effect. */
    static final class Crashing implements SagaStep {
        final SagaStep real;
        volatile When armed;

        Crashing(SagaStep real) {
            this.real = real;
        }

        @Override public BookingStep id() { return real.id(); }
        @Override public boolean applies(SagaContext ctx) { return real.applies(ctx); }
        @Override public StepResult execute(SagaContext ctx) { return around(() -> real.execute(ctx)); }
        @Override public StepResult compensate(SagaContext ctx) { return around(() -> real.compensate(ctx)); }

        private StepResult around(java.util.function.Supplier<StepResult> call) {
            When when = armed;
            armed = null;
            if (when == When.BEFORE_EFFECT) {
                throw new Crash("before " + id());
            }
            StepResult r = call.get();
            if (when == When.AFTER_EFFECT) {
                throw new Crash("after " + id());
            }
            return r;
        }
    }

    FakeRewards rewards;
    FakePayments payments;
    List<Crashing> steps;
    SagaOrchestrator orchestrator;
    SagaRunner runner;
    BookingCancellation cancellation;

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
        new FlightSeeder(jdbc, dataSource, CLOCK, ZoneId.of("Asia/Kolkata"), FareTemplate.DEFAULT).seed(LocalDate.of(2026, 6, 15), 14);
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
        steps = List.of(
                new Crashing(new HoldInventoryStep(holds)),
                new Crashing(new ReserveCoinsStep(rewards)),
                new Crashing(new AuthorizePaymentStep(payments, holds, Duration.ofMinutes(5))),
                new Crashing(new IssueTicketStep(jdbc, holds, new PnrGenerator(), CLOCK, dataSource)),
                new Crashing(new CommitCoinsStep(rewards)),
                new Crashing(new CapturePaymentStep(payments)),
                new Crashing(new RefundPaymentStep(payments)),
                new Crashing(new RefundCoinsStep(rewards)),
                new Crashing(new ReleaseSeatsStep(holds)));
        orchestrator = new SagaOrchestrator(sagas, List.copyOf(steps),
                new SagaBackoff(Duration.ofSeconds(1), Duration.ofMinutes(1), () -> 0L), CLOCK, dataSource, LEASE, 3,
                new SimpleMeterRegistry(), new BookingEvents(jdbc, new OutboxRepository(jdbc), CLOCK));
        runner = new SagaRunner(sagas, orchestrator, CLOCK);
        cancellation = new BookingCancellation(jdbc, sagas, CLOCK, dataSource);
        // Sagas left unfinished by earlier tests would be driven by this test's runner (and fakes): park them.
        jdbc.sql("UPDATE saga_instances SET next_retry_at = TIMESTAMPTZ '2100-01-01' WHERE state NOT IN ('CONFIRMED','COMPENSATED','CANCELLED')").update();
    }

    Crashing step(BookingStep id) {
        return steps.stream().filter(s -> s.id() == id).findFirst().orElseThrow();
    }

    // ------------------------------------------------------------------ crash anywhere, recover

    @ParameterizedTest(name = "crash {0} of each forward step")
    @EnumSource(When.class)
    void aWorkerDyingAroundAnyForwardStepIsRecoveredWithEveryEffectExactlyOnce(When when) {
        for (BookingStep crashAt : BookingStep.forward()) {
            Booking b = newBooking(2, 100, "tok_visa");
            step(crashAt).armed = when;
            assertThatThrownBy(() -> orchestrator.runUntilWaiting(b.saga, 20)).isInstanceOf(Crash.class);
            assertThat(bookingStatus(b)).as("nothing final after a crash at %s", crashAt).isEqualTo("PENDING");

            assertThat(runner.runDue(50, 20)).as("leased: nobody may take it over yet").isZero();
            CLOCK.advance(LEASE.plusSeconds(1));
            assertThat(runner.runDue(50, 20)).isEqualTo(1);

            String ref = b.id.toString();
            assertThat(sagaState(b)).as("crash %s %s", when, crashAt).isEqualTo(SagaState.CONFIRMED);
            assertThat(bookingStatus(b)).isEqualTo("CONFIRMED");
            assertThat(holdStatus(b)).isEqualTo("CONFIRMED");
            assertThat(seats(b.bucket)).isEqualTo(28);
            assertThat(tickets(b)).hasSize(2);
            assertThat(rewards.reservations).containsEntry(ref, "COMMITTED");
            assertThat(payments.payments).containsEntry(ref, "CAPTURED");
            assertThat(events(b, "booking.confirmed")).isEqualTo(1);
            assertThat(events(b, "booking.failed")).isZero();
        }
        int sagasRun = BookingStep.forward().size();
        assertThat(rewards.reserveEffects.get()).isEqualTo(sagasRun);
        assertThat(rewards.commitEffects.get()).isEqualTo(sagasRun);
        assertThat(payments.authorizeEffects.get()).isEqualTo(sagasRun);
        assertThat(payments.captureEffects.get()).isEqualTo(sagasRun);
        assertThat(invariant.violations()).isEmpty();
    }

    @ParameterizedTest(name = "crash {0} of each compensation")
    @EnumSource(When.class)
    void aWorkerDyingWhileCompensatingIsRecoveredToCompensated(When when) {
        for (BookingStep crashAt : List.of(BookingStep.RESERVE_COINS, BookingStep.HOLD_INVENTORY)) {
            Booking b = newBooking(1, 100, "tok_decline_do_not_honor");
            orchestrator.runUntilWaiting(b.saga, 3); // hold, coins, declined -> COMPENSATING_COINS
            step(crashAt).armed = when;
            assertThatThrownBy(() -> orchestrator.runUntilWaiting(b.saga, 20)).isInstanceOf(Crash.class);
            CLOCK.advance(LEASE.plusSeconds(1));
            runner.runDue(50, 20);

            assertThat(sagaState(b)).as("crash %s compensating %s", when, crashAt).isEqualTo(SagaState.COMPENSATED);
            assertThat(bookingStatus(b)).isEqualTo("FAILED");
            assertThat(rewards.reservations).containsEntry(b.id.toString(), "RELEASED");
            assertThat(holdStatus(b)).isEqualTo("RELEASED");
            assertThat(seats(b.bucket)).isEqualTo(30);
            assertThat(events(b, "booking.failed")).isEqualTo(1);
            assertThat(eventField(b, "booking.failed", "reason")).isEqualTo("PAYMENT_DECLINED: do_not_honor");
        }
        assertThat(rewards.releaseEffects.get()).isEqualTo(2);
    }

    // ------------------------------------------------------------------ cancellation (S27)

    Booking confirmedBooking(long coins) {
        Booking b = newBooking(2, coins, "tok_visa");
        assertThat(orchestrator.runUntilWaiting(b.saga, 20)).isEqualTo(SagaState.CONFIRMED);
        return b;
    }

    @ParameterizedTest(name = "crash {0} of each cancellation step")
    @EnumSource(When.class)
    void aWorkerDyingAroundAnyCancellationStepIsRecoveredWithEveryRefundExactlyOnce(When when) {
        for (BookingStep crashAt : BookingStep.cancellation()) {
            Booking b = confirmedBooking(100);
            assertThat(seats(b.bucket)).isEqualTo(28);
            assertThat(cancellation.cancel(b.id, b.user).started()).isTrue();
            assertThat(bookingStatus(b)).isEqualTo("CANCELLING");
            step(crashAt).armed = when;
            assertThatThrownBy(() -> orchestrator.runUntilWaiting(b.saga, 20)).isInstanceOf(Crash.class);
            assertThat(bookingStatus(b)).as("nothing final after a crash at %s", crashAt).isEqualTo("CANCELLING");

            CLOCK.advance(LEASE.plusSeconds(1));
            assertThat(runner.runDue(50, 20)).isEqualTo(1);

            String ref = b.id.toString();
            assertThat(sagaState(b)).as("crash %s %s", when, crashAt).isEqualTo(SagaState.CANCELLED);
            assertThat(bookingStatus(b)).isEqualTo("CANCELLED");
            assertThat(holdStatus(b)).isEqualTo("CANCELLED");
            assertThat(seats(b.bucket)).isEqualTo(30);
            assertThat(rewards.reservations).containsEntry(ref, "REFUNDED");
            assertThat(payments.payments).containsEntry(ref, "REFUNDED");
            assertThat(events(b, "booking.confirmed")).isEqualTo(1);
            assertThat(events(b, "booking.cancelled")).isEqualTo(1);
            assertThat(eventField(b, "booking.cancelled", "coins_refunded")).isEqualTo("100");
            assertThat(cancellation.cancel(b.id, b.user).started()).as("cancelling again changes nothing").isFalse();
        }
        int sagasRun = BookingStep.cancellation().size();
        assertThat(rewards.refundEffects.get()).isEqualTo(sagasRun);
        assertThat(payments.refundEffects.get()).isEqualTo(sagasRun);
        assertThat(invariant.violations()).isEmpty();
    }

    @Test
    void onlyAConfirmedBookingCanBeCancelledOnlyByItsOwnerAndOnlyBeforeDeparture() {
        Booking pending = newBooking(1, 0, "tok_visa"); // its saga has not run
        assertThatThrownBy(() -> cancellation.cancel(pending.id, pending.user))
                .isInstanceOf(ConflictException.class).hasMessageContaining("PENDING");
        Booking failed = newBooking(1, 0, "tok_decline_do_not_honor");
        assertThat(orchestrator.runUntilWaiting(failed.saga, 20)).isEqualTo(SagaState.COMPENSATED);
        assertThatThrownBy(() -> cancellation.cancel(failed.id, failed.user))
                .isInstanceOf(ConflictException.class).hasMessageContaining("FAILED");

        Booking b = confirmedBooking(0);
        assertThatThrownBy(() -> cancellation.cancel(b.id, UUID.randomUUID())).isInstanceOf(NotFoundException.class);
        Instant departure = jdbc.sql("""
                SELECT fi.departure_at FROM fare_buckets fb JOIN flight_instances fi ON fi.id = fb.flight_instance_id
                WHERE fb.id = :b""").param("b", b.bucket).query(Timestamp.class).single().toInstant();
        CLOCK.set(departure);
        assertThatThrownBy(() -> cancellation.cancel(b.id, b.user))
                .isInstanceOf(ConflictException.class).hasMessageContaining("departed");
        assertThat(bookingStatus(b)).isEqualTo("CONFIRMED");
        assertThat(sagaState(b)).isEqualTo(SagaState.CONFIRMED);
    }

    /**
     * Two cancel requests for one booking at once (a double tap), 30 times: exactly one starts the
     * cancellation and the other sees it under way. Break-it: without FOR UPDATE on the booking row,
     * both read CONFIRMED, and the loser fails on the saga it can no longer re-open.
     */
    @Test
    void twoCancelsAtOnceStartOneCancellation() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 30; i++) {
                Booking b = confirmedBooking(0);
                CyclicBarrier barrier = new CyclicBarrier(2);
                List<Future<Boolean>> both = new ArrayList<>();
                for (int t = 0; t < 2; t++) {
                    both.add(pool.submit(() -> {
                        barrier.await(10, TimeUnit.SECONDS);
                        return cancellation.cancel(b.id, b.user).started();
                    }));
                }
                int started = 0;
                for (Future<Boolean> f : both) {
                    started += f.get(10, TimeUnit.SECONDS) ? 1 : 0;
                }
                assertThat(started).as("iteration %d", i).isEqualTo(1);
                assertThat(sagaState(b)).isEqualTo(SagaState.CANCELLING_PAYMENT);
                // park it: this test is about the request, not the saga
                jdbc.sql("UPDATE saga_instances SET next_retry_at = TIMESTAMPTZ '2100-01-01' WHERE id = :s").param("s", b.saga).update();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    // ------------------------------------------------------------------ after the pivot: retry, never undo

    /**
     * Capture is down for longer than the pre-pivot retry budget (3). The saga keeps retrying with
     * backoff, never compensates, and the booking stays PENDING until the money is actually captured.
     * Break-it: treating a post-pivot failure like a pre-pivot one (compensate) fails this test.
     */
    @Test
    void afterThePivotFailuresAreRetriedUntilTheyPassAndConfirmedMeansCommittedAndCaptured() {
        Booking b = newBooking(1, 100, "tok_visa");
        for (int i = 0; i < 8; i++) {
            payments.scriptCapture.add(new RemoteResult.Unavailable<>("503 from payment", false));
        }
        payments.scriptCapture.add(new RemoteResult.Rejected<>(409, "IDEMPOTENCY_KEY_MISMATCH", "a bug, say")); // still retried
        assertThat(orchestrator.runUntilWaiting(b.saga, 20)).isEqualTo(SagaState.COINS_COMMITTED);
        for (int round = 0; round < 12 && sagaState(b) != SagaState.CONFIRMED; round++) {
            assertThat(bookingStatus(b)).as("not confirmed while the payment is uncaptured").isEqualTo("PENDING");
            assertThat(sagaState(b).direction()).isEqualTo(com.travelrewards.booking.saga.SagaState.Direction.FORWARD);
            CLOCK.advance(Duration.ofMinutes(2));
            runner.runDue(50, 20);
        }
        assertThat(sagaState(b)).isEqualTo(SagaState.CONFIRMED);
        assertThat(payments.calls.stream().filter(c -> c.startsWith("capture")).count()).isEqualTo(10);
        assertThat(payments.captureEffects.get()).isEqualTo(1);
        assertThat(bookingStatus(b)).isEqualTo("CONFIRMED");
        assertThat(events(b, "booking.confirmed")).isEqualTo(1);
    }

    @Test
    void aReservationThatExpiredBeforeCommitLeavesTheSagaRetryingAndCountedAsStuck() {
        Booking b = newBooking(1, 100, "tok_visa");
        rewards.scriptCommit.add(new RemoteResult.Rejected<>(409, "RESERVATION_EXPIRED", "expired"));
        rewards.scriptCommit.add(new RemoteResult.Rejected<>(409, "RESERVATION_EXPIRED", "expired"));
        orchestrator.runUntilWaiting(b.saga, 20);
        assertThat(sagaState(b)).isEqualTo(SagaState.TICKETED);
        assertThat(sagas.countStuck(CLOCK.instant().minus(Duration.ofMinutes(15)))).isZero();

        CLOCK.advance(Duration.ofMinutes(16));
        runner.runDue(50, 20); // second rejection
        assertThat(sagaState(b)).isEqualTo(SagaState.TICKETED);
        assertThat(bookingStatus(b)).isEqualTo("PENDING");
        assertThat(sagas.countStuck(CLOCK.instant().minus(Duration.ofMinutes(15)))).isEqualTo(1);
        assertThat(lastLog(b)).contains("COINS_NOT_COMMITTED: RESERVATION_EXPIRED");

        runner.runDue(50, 20); // not due yet (backoff)
        CLOCK.advance(Duration.ofMinutes(2));
        runner.runDue(50, 20); // an operator fixed it in rewards: the next try passes
        assertThat(sagaState(b)).isEqualTo(SagaState.CONFIRMED);
        assertThat(sagas.countStuck(CLOCK.instant().minus(Duration.ofMinutes(15)))).isZero();
    }

    // ------------------------------------------------------------------ several workers, one outcome

    /**
     * Twenty sagas, twenty threads all running the recovery loop at once (as on several instances):
     * every saga is driven by whoever claims it, every booking ends CONFIRMED with one event.
     */
    @Test
    void concurrentRunnersFinishEverySagaOnceWithOneEventEach() throws Exception {
        List<Booking> bookings = new ArrayList<>();
        for (int i = 0; i < POOL; i++) {
            bookings.add(newBooking(1, 50, "tok_visa"));
        }
        CyclicBarrier barrier = new CyclicBarrier(POOL);
        ExecutorService pool = Executors.newFixedThreadPool(POOL);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < POOL; t++) {
                futures.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    for (int k = 0; k < 5; k++) {
                        runner.runDue(POOL, 20);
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
        for (Booking b : bookings) {
            assertThat(sagaState(b)).isEqualTo(SagaState.CONFIRMED);
            assertThat(events(b, "booking.confirmed")).isEqualTo(1);
        }
        assertThat(rewards.commitEffects.get()).isEqualTo(POOL);
        assertThat(payments.captureEffects.get()).isEqualTo(POOL);
        assertThat(invariant.violations()).isEmpty();
    }

    // ------------------------------------------------------------------ helpers

    record Booking(UUID id, UUID saga, UUID user, UUID bucket) {}

    static synchronized UUID freshBucket() {
        return qBuckets.removeFirst();
    }

    Booking newBooking(int pax, long coins, String cardToken) {
        UUID bucket = freshBucket();
        long price = jdbc.sql("SELECT price_paise FROM fare_buckets WHERE id = :id").param("id", bucket).query(Long.class).single();
        long total = price * pax;
        long cash = total - coins * 100;
        UUID id = UUID.randomUUID();
        UUID saga = UUID.randomUUID();
        UUID user = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO bookings (id, user_id, status, fare_bucket_id, passenger_count, total_paise, coins_used, cash_paise,
                                      idempotency_key, created_at)
                VALUES (:id, :user, 'PENDING', :bucket, :pax, :total, :coins, :cash, :key, :now)""")
                .param("id", id).param("user", user).param("bucket", bucket).param("pax", pax).param("total", total)
                .param("coins", coins).param("cash", cash).param("key", UUID.randomUUID().toString())
                .param("now", Timestamp.from(CLOCK.instant())).update();
        for (int i = 1; i <= pax; i++) {
            jdbc.sql("""
                    INSERT INTO passengers (id, booking_id, seq, first_name, last_name, dob, gender)
                    VALUES (:id, :b, :seq, 'Asha', 'Rao', DATE '1990-01-01', 'F')""")
                    .param("id", UUID.randomUUID()).param("b", id).param("seq", i).update();
        }
        String ctx = "{\"user_id\":\"" + user + "\",\"fare_bucket_id\":\"" + bucket + "\",\"quantity\":" + pax
                + ",\"total_paise\":" + total + ",\"coins\":" + coins + ",\"cash_paise\":" + cash
                + ",\"card_token\":\"" + cardToken + "\"}";
        jdbc.sql("""
                INSERT INTO saga_instances (id, booking_id, state, next_retry_at, context)
                VALUES (:id, :b, 'STARTED', :now, CAST(:ctx AS JSONB))""")
                .param("id", saga).param("b", id).param("now", Timestamp.from(CLOCK.instant())).param("ctx", ctx).update();
        return new Booking(id, saga, user, bucket);
    }

    SagaState sagaState(Booking b) {
        return sagas.find(b.saga).orElseThrow().state();
    }

    String holdStatus(Booking b) {
        return jdbc.sql("SELECT status FROM holds WHERE booking_id = :b").param("b", b.id).query(String.class).single();
    }

    int seats(UUID bucket) {
        return jdbc.sql("SELECT seats_available FROM fare_buckets WHERE id = :id").param("id", bucket).query(Integer.class).single();
    }

    List<String> tickets(Booking b) {
        return jdbc.sql("SELECT ticket_no FROM tickets WHERE booking_id = :b").param("b", b.id).query(String.class).list();
    }

    String bookingStatus(Booking b) {
        return jdbc.sql("SELECT status FROM bookings WHERE id = :b").param("b", b.id).query(String.class).single();
    }

    int events(Booking b, String type) {
        return jdbc.sql("""
                SELECT COUNT(*)::int FROM outbox
                WHERE topic = 'booking.events.v1' AND aggregate_id = :b AND payload->>'event_type' = :type""")
                .param("b", b.id.toString()).param("type", type).query(Integer.class).single();
    }

    String eventField(Booking b, String type, String field) {
        return jdbc.sql("SELECT payload->'payload'->>:field FROM outbox WHERE aggregate_id = :b AND payload->>'event_type' = :type")
                .param("field", field).param("b", b.id.toString()).param("type", type).query(String.class).single();
    }

    String lastLog(Booking b) {
        return jdbc.sql("SELECT coalesce(detail, '') FROM saga_step_log WHERE saga_id = :s ORDER BY id DESC LIMIT 1")
                .param("s", b.saga).query(String.class).single();
    }
}
