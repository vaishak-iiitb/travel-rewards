package com.travelrewards.booking.saga;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.travelrewards.booking.flights.FareTemplate;
import com.travelrewards.booking.flights.FlightSeeder;
import com.travelrewards.booking.saga.SagaOrchestrator.Outcome;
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
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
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
 * The orchestrator with scripted fake steps (no remote calls yet: S20/S21) against real Postgres.
 * Each fake step records its calls in a shared journal, so the tests can check order and counts.
 */
@Testcontainers
class SagaOrchestratorTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    static final int POOL = 8;
    static final Instant START = Instant.parse("2026-06-10T00:00:00Z");
    static final MutableClock CLOCK = new MutableClock(START);
    static final Duration LEASE = Duration.ofSeconds(30);
    static HikariDataSource dataSource;
    static JdbcClient jdbc;
    static SagaRepository repo;
    static UUID bucket;

    /** Scripted results per (step, direction); an empty script means Done. Thread-safe enough for the tests. */
    static final class FakeStep implements SagaStep {
        final BookingStep id;
        final Deque<Supplier<StepResult>> forward = new ArrayDeque<>();
        final Deque<Supplier<StepResult>> backward = new ArrayDeque<>();
        final List<String> journal;
        volatile long delayMs;
        volatile Runnable onExecute = () -> {};

        FakeStep(BookingStep id, List<String> journal) {
            this.id = id;
            this.journal = journal;
        }

        @Override public BookingStep id() { return id; }

        @Override public boolean applies(SagaContext ctx) {
            return switch (id) {
                case RESERVE_COINS, COMMIT_COINS -> ctx.getLong("coins") > 0;
                case AUTHORIZE_PAYMENT, CAPTURE_PAYMENT -> ctx.getLong("cash_paise") > 0;
                default -> true;
            };
        }

        @Override public StepResult execute(SagaContext ctx) {
            journal.add("do " + id);
            onExecute.run();
            sleep(delayMs);
            Supplier<StepResult> next;
            synchronized (forward) {
                next = forward.poll();
            }
            return next == null ? StepResult.done(Map.of(id.name().toLowerCase() + "_ref", "ref-" + id)) : next.get();
        }

        @Override public StepResult compensate(SagaContext ctx) {
            journal.add("undo " + id);
            Supplier<StepResult> next;
            synchronized (backward) {
                next = backward.poll();
            }
            return next == null ? StepResult.done() : next.get();
        }
    }

    List<String> journal;
    Map<BookingStep, FakeStep> steps;
    SimpleMeterRegistry meters;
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
        new FlightSeeder(jdbc, dataSource, CLOCK, ZoneId.of("Asia/Kolkata"), FareTemplate.DEFAULT).seed(LocalDate.of(2026, 6, 15), 1);
        bucket = jdbc.sql("SELECT id FROM fare_buckets ORDER BY id LIMIT 1").query(UUID.class).single();
        repo = new SagaRepository(jdbc, new ObjectMapper());
    }

    @AfterAll
    static void close() {
        dataSource.close();
    }

    @BeforeEach
    void fresh() {
        CLOCK.set(START);
        journal = Collections.synchronizedList(new ArrayList<>());
        steps = new EnumMap<>(BookingStep.class);
        for (BookingStep s : BookingStep.values()) {
            steps.put(s, new FakeStep(s, journal));
        }
        meters = new SimpleMeterRegistry();
        orchestrator = new SagaOrchestrator(repo, List.copyOf(steps.values()),
                new SagaBackoff(Duration.ofSeconds(1), Duration.ofMinutes(1), () -> 0L), CLOCK, dataSource, LEASE, 3, meters);
    }

    // --- forward ---

    @Test
    void allStepsSucceedTheSagaIsConfirmedAndSoIsTheBooking() {
        Ids ids = newSaga(500, 100_000);
        assertThat(orchestrator.runUntilWaiting(ids.saga, 20)).isEqualTo(SagaState.CONFIRMED);

        assertThat(journal).containsExactly("do HOLD_INVENTORY", "do RESERVE_COINS", "do AUTHORIZE_PAYMENT",
                "do ISSUE_TICKET", "do COMMIT_COINS", "do CAPTURE_PAYMENT");
        assertThat(bookingStatus(ids.booking)).isEqualTo("CONFIRMED");
        assertThat(log(ids.saga)).containsExactly(
                "FORWARD HOLD_INVENTORY STARTED", "FORWARD HOLD_INVENTORY SUCCEEDED",
                "FORWARD RESERVE_COINS STARTED", "FORWARD RESERVE_COINS SUCCEEDED",
                "FORWARD AUTHORIZE_PAYMENT STARTED", "FORWARD AUTHORIZE_PAYMENT SUCCEEDED",
                "FORWARD ISSUE_TICKET STARTED", "FORWARD ISSUE_TICKET SUCCEEDED",
                "FORWARD COMMIT_COINS STARTED", "FORWARD COMMIT_COINS SUCCEEDED",
                "FORWARD CAPTURE_PAYMENT STARTED", "FORWARD CAPTURE_PAYMENT SUCCEEDED");
        Saga saga = repo.find(ids.saga).orElseThrow();
        assertThat(saga.context()).containsEntry("hold_inventory_ref", "ref-HOLD_INVENTORY")
                .containsEntry("capture_payment_ref", "ref-CAPTURE_PAYMENT").containsEntry("coins", 500);
        assertThat(orchestrator.advance(ids.saga)).as("terminal").isEqualTo(Outcome.NOTHING_TO_DO);
        // S24: every step that ran is timed, tagged by step, direction and result
        assertThat(meters.find("booking.saga.step.duration").tags("step", "ISSUE_TICKET", "direction", "FORWARD", "result", "done")
                .timer().count()).isEqualTo(1);
        assertThat(meters.find("booking.saga.step.duration").timers()).hasSize(6);
    }

    @Test
    void stepsThatDoNotApplyAreSkippedNotRun() {
        Ids ids = newSaga(0, 100_000); // no coins
        assertThat(orchestrator.runUntilWaiting(ids.saga, 20)).isEqualTo(SagaState.CONFIRMED);
        assertThat(journal).doesNotContain("do RESERVE_COINS", "do COMMIT_COINS");
        assertThat(log(ids.saga)).contains("FORWARD RESERVE_COINS SKIPPED", "FORWARD COMMIT_COINS SKIPPED");
    }

    @Test
    void aTransientFailureIsRetriedAfterTheBackoffWithTheSameStep() {
        Ids ids = newSaga(500, 100_000);
        steps.get(BookingStep.HOLD_INVENTORY).forward.add(() -> new StepResult.Retry("db blip"));
        steps.get(BookingStep.HOLD_INVENTORY).forward.add(() -> { throw new IllegalStateException("boom"); });

        assertThat(orchestrator.advance(ids.saga)).isEqualTo(Outcome.RETRY_SCHEDULED);
        Saga s = repo.find(ids.saga).orElseThrow();
        assertThat(s.state()).isEqualTo(SagaState.STARTED);
        assertThat(s.attempt()).isEqualTo(1);
        assertThat(s.nextRetryAt()).isEqualTo(START.plusMillis(500));
        assertThat(orchestrator.advance(ids.saga)).as("not due yet").isEqualTo(Outcome.NOTHING_TO_DO);

        CLOCK.advance(Duration.ofMillis(500));
        assertThat(orchestrator.advance(ids.saga)).as("an exception is a retry too").isEqualTo(Outcome.RETRY_SCHEDULED);
        assertThat(repo.find(ids.saga).orElseThrow().nextRetryAt()).isEqualTo(CLOCK.instant().plusMillis(1000));
        CLOCK.advance(Duration.ofSeconds(1));
        assertThat(orchestrator.runUntilWaiting(ids.saga, 20)).isEqualTo(SagaState.CONFIRMED);
        assertThat(log(ids.saga)).contains("FORWARD HOLD_INVENTORY RETRYING");
    }

    // --- failure before the pivot: compensate in reverse ---

    @Test
    void aDefinitiveFailureBeforeThePivotUndoesTheEarlierStepsInReverse() {
        Ids ids = newSaga(500, 100_000);
        steps.get(BookingStep.AUTHORIZE_PAYMENT).forward.add(() -> new StepResult.Failed("DECLINED: insufficient_funds"));

        assertThat(orchestrator.runUntilWaiting(ids.saga, 20)).isEqualTo(SagaState.COMPENSATED);
        assertThat(journal).containsExactly("do HOLD_INVENTORY", "do RESERVE_COINS", "do AUTHORIZE_PAYMENT",
                "undo RESERVE_COINS", "undo HOLD_INVENTORY");
        assertThat(bookingStatus(ids.booking)).isEqualTo("FAILED");
        assertThat(failureReason(ids.booking)).isEqualTo("DECLINED: insufficient_funds");
        assertThat(log(ids.saga)).contains("FORWARD AUTHORIZE_PAYMENT FAILED",
                "COMPENSATE RESERVE_COINS SUCCEEDED", "COMPENSATE HOLD_INVENTORY SUCCEEDED");
    }

    @Test
    void whenRetriesRunOutTheUncertainStepIsUndoneToo() {
        Ids ids = newSaga(500, 100_000);
        for (int i = 0; i < 3; i++) {
            steps.get(BookingStep.AUTHORIZE_PAYMENT).forward.add(() -> new StepResult.Retry("read timeout"));
        }
        assertThat(orchestrator.runUntilWaiting(ids.saga, 20)).isEqualTo(SagaState.COINS_RESERVED);
        CLOCK.advance(Duration.ofMinutes(1));
        assertThat(orchestrator.runUntilWaiting(ids.saga, 20)).isEqualTo(SagaState.COINS_RESERVED);
        CLOCK.advance(Duration.ofMinutes(1));
        assertThat(orchestrator.runUntilWaiting(ids.saga, 20)).isEqualTo(SagaState.COMPENSATED);

        assertThat(journal).containsExactly("do HOLD_INVENTORY", "do RESERVE_COINS",
                "do AUTHORIZE_PAYMENT", "do AUTHORIZE_PAYMENT", "do AUTHORIZE_PAYMENT",
                "undo AUTHORIZE_PAYMENT", "undo RESERVE_COINS", "undo HOLD_INVENTORY");
        assertThat(failureReason(ids.booking)).startsWith("AUTHORIZE_PAYMENT gave up after 3 attempts");
    }

    @Test
    void aFailedPivotStillCompensatesEverythingBeforeIt() {
        Ids ids = newSaga(500, 100_000);
        steps.get(BookingStep.ISSUE_TICKET).forward.add(() -> new StepResult.Failed("HOLD_EXPIRED"));
        assertThat(orchestrator.runUntilWaiting(ids.saga, 20)).isEqualTo(SagaState.COMPENSATED);
        assertThat(journal).endsWith("do ISSUE_TICKET", "undo AUTHORIZE_PAYMENT", "undo RESERVE_COINS", "undo HOLD_INVENTORY");
        assertThat(failureReason(ids.booking)).isEqualTo("HOLD_EXPIRED");
    }

    @Test
    void aFirstStepThatFailsHasNothingToUndo() {
        Ids ids = newSaga(0, 100_000);
        steps.get(BookingStep.HOLD_INVENTORY).forward.add(() -> new StepResult.Failed("SOLD_OUT"));
        assertThat(orchestrator.runUntilWaiting(ids.saga, 20)).isEqualTo(SagaState.COMPENSATED);
        assertThat(journal).containsExactly("do HOLD_INVENTORY");
        assertThat(bookingStatus(ids.booking)).isEqualTo("FAILED");
    }

    @Test
    void aCompensationThatFailsIsRetriedUntilItSucceeds() {
        Ids ids = newSaga(500, 100_000);
        steps.get(BookingStep.AUTHORIZE_PAYMENT).forward.add(() -> new StepResult.Failed("DECLINED"));
        steps.get(BookingStep.RESERVE_COINS).backward.add(() -> new StepResult.Retry("rewards 503"));
        steps.get(BookingStep.RESERVE_COINS).backward.add(() -> new StepResult.Failed("weird"));
        steps.get(BookingStep.RESERVE_COINS).backward.add(() -> { throw new IllegalStateException("timeout"); });
        for (int i = 0; i < 4; i++) {
            orchestrator.runUntilWaiting(ids.saga, 20);
            CLOCK.advance(Duration.ofMinutes(1));
        }
        assertThat(repo.find(ids.saga).orElseThrow().state()).isEqualTo(SagaState.COMPENSATED);
        assertThat(journal.stream().filter("undo RESERVE_COINS"::equals)).hasSize(4);
        assertThat(journal).endsWith("undo HOLD_INVENTORY");
    }

    @Test
    void withoutCoinsTheCoinCompensationIsSkipped() {
        Ids ids = newSaga(0, 100_000);
        steps.get(BookingStep.AUTHORIZE_PAYMENT).forward.add(() -> new StepResult.Failed("DECLINED"));
        assertThat(orchestrator.runUntilWaiting(ids.saga, 20)).isEqualTo(SagaState.COMPENSATED);
        assertThat(journal).containsExactly("do HOLD_INVENTORY", "do AUTHORIZE_PAYMENT", "undo HOLD_INVENTORY");
        assertThat(log(ids.saga)).contains("COMPENSATE RESERVE_COINS SKIPPED");
    }

    // --- after the pivot: forward only ---

    /**
     * Break-it: letting a Failed after the pivot reach SagaTransitions (dropping the RETRIABLE guard
     * in the orchestrator) throws, and the saga is stuck at TICKETED with no record of the attempt.
     */
    @Test
    void afterThePivotFailuresAreRetriedForeverAndNeverCompensated() {
        Ids ids = newSaga(500, 100_000);
        steps.get(BookingStep.CAPTURE_PAYMENT).forward.add(() -> new StepResult.Failed("gateway says no"));
        for (int i = 0; i < 5; i++) {
            steps.get(BookingStep.CAPTURE_PAYMENT).forward.add(() -> new StepResult.Retry("timeout"));
        }
        for (int i = 0; i < 7; i++) {
            orchestrator.runUntilWaiting(ids.saga, 20);
            CLOCK.advance(Duration.ofMinutes(1));
        }
        assertThat(repo.find(ids.saga).orElseThrow().state()).isEqualTo(SagaState.CONFIRMED);
        assertThat(journal).noneMatch(j -> j.startsWith("undo"));
        assertThat(journal.stream().filter("do CAPTURE_PAYMENT"::equals)).as("6 failures, more than the 3-attempt limit, then success").hasSize(7);
    }

    // --- concurrency, crashes, lost claims ---

    /**
     * Break-it: without {@code version = :version} in the claim, several workers claim the same saga
     * and the step runs more than once.
     */
    @Test
    void concurrentWorkersOnOneSagaRunTheStepOnce() throws Exception {
        Ids ids = newSaga(500, 100_000);
        steps.get(BookingStep.HOLD_INVENTORY).delayMs = 200;
        CyclicBarrier barrier = new CyclicBarrier(POOL);
        ExecutorService pool = Executors.newFixedThreadPool(POOL);
        List<Outcome> outcomes = new ArrayList<>();
        try {
            List<Future<Outcome>> futures = new ArrayList<>();
            for (int i = 0; i < POOL; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return orchestrator.advance(ids.saga);
                }));
            }
            for (Future<Outcome> f : futures) {
                outcomes.add(f.get(30, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(outcomes.stream().filter(o -> o == Outcome.ADVANCED)).hasSize(1);
        assertThat(outcomes.stream().filter(o -> o == Outcome.NOTHING_TO_DO)).hasSize(POOL - 1);
        assertThat(journal).containsExactly("do HOLD_INVENTORY");
        Saga s = repo.find(ids.saga).orElseThrow();
        assertThat(s.state()).isEqualTo(SagaState.INVENTORY_HELD);
        assertThat(s.version()).as("one claim + one record").isEqualTo(2);
        assertThat(log(ids.saga)).containsExactly("FORWARD HOLD_INVENTORY STARTED", "FORWARD HOLD_INVENTORY SUCCEEDED");
    }

    @Test
    void aWorkerThatDiesMidStepIsReplacedWhenItsLeaseRunsOut() {
        Ids ids = newSaga(500, 100_000);
        Saga s = repo.find(ids.saga).orElseThrow();
        assertThat(repo.claim(ids.saga, s.version(), CLOCK.instant(), CLOCK.instant().plus(LEASE))).isTrue(); // then "crash"

        assertThat(orchestrator.advance(ids.saga)).as("still leased").isEqualTo(Outcome.NOTHING_TO_DO);
        new SagaRunner(repo, orchestrator, CLOCK).runDue(100, 20); // (other tests' sagas may be due too)
        assertThat(repo.find(ids.saga).orElseThrow().state()).as("the runner skips a leased saga").isEqualTo(SagaState.STARTED);
        assertThat(journal).doesNotContain("do HOLD_INVENTORY");
        CLOCK.advance(LEASE);
        new SagaRunner(repo, orchestrator, CLOCK).runDue(100, 20);
        assertThat(repo.find(ids.saga).orElseThrow().state()).isEqualTo(SagaState.CONFIRMED);
    }

    /**
     * A worker stalls inside a step past its lease; a second worker claims the saga and finishes the
     * same step. The first worker's result is refused (version moved on): no second state change, no
     * second SUCCEEDED row. Break-it: without {@code version = :version} in record, the stale worker
     * overwrites the state and logs the step twice.
     */
    @Test
    void aStaleWorkersResultIsRefused() {
        Ids ids = newSaga(500, 100_000);
        FakeStep hold = steps.get(BookingStep.HOLD_INVENTORY);
        List<Outcome> inner = new ArrayList<>();
        hold.onExecute = () -> {
            hold.onExecute = () -> {};
            CLOCK.advance(LEASE.plusSeconds(1));    // the first worker stalls past its lease...
            inner.add(orchestrator.advance(ids.saga)); // ...and a second worker takes over
        };
        assertThat(orchestrator.advance(ids.saga)).isEqualTo(Outcome.LOST);
        assertThat(inner).containsExactly(Outcome.ADVANCED);
        assertThat(journal).containsExactly("do HOLD_INVENTORY", "do HOLD_INVENTORY");
        assertThat(repo.find(ids.saga).orElseThrow().state()).isEqualTo(SagaState.INVENTORY_HELD);
        assertThat(log(ids.saga)).containsExactly("FORWARD HOLD_INVENTORY STARTED", "FORWARD HOLD_INVENTORY STARTED",
                "FORWARD HOLD_INVENTORY SUCCEEDED");
    }

    @Test
    void theRunnerDrivesEveryDueSaga() {
        List<Ids> all = List.of(newSaga(0, 1000), newSaga(10, 1000), newSaga(10, 0));
        assertThat(new SagaRunner(repo, orchestrator, CLOCK).runDue(100, 20)).isGreaterThanOrEqualTo(3);
        for (Ids ids : all) {
            assertThat(repo.find(ids.saga).orElseThrow().state()).isEqualTo(SagaState.CONFIRMED);
        }
    }

    /**
     * With 4 workers the runner drives 4 due sagas at the same time: each one's first step waits until
     * all 4 have reached it. Break-it: the serial runner (no pool) let only one in at a time, so every
     * wait timed out.
     */
    @Test
    void aRunnerWithWorkersDrivesDueSagasInParallelAndEachStepOnce() throws Exception {
        List<Ids> mine = List.of(newSaga(0, 1000), newSaga(0, 1000), newSaga(0, 1000), newSaga(0, 1000));
        java.util.concurrent.CountDownLatch together = new java.util.concurrent.CountDownLatch(4);
        java.util.concurrent.atomic.AtomicInteger timedOut = new java.util.concurrent.atomic.AtomicInteger();
        FakeStep hold = steps.get(BookingStep.HOLD_INVENTORY);
        hold.onExecute = () -> {
            together.countDown();
            try {
                if (!together.await(3, java.util.concurrent.TimeUnit.SECONDS)) {
                    timedOut.incrementAndGet();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(4);
        try {
            new SagaRunner(repo, orchestrator, CLOCK, pool).runDue(100, 20);
        } finally {
            pool.shutdownNow();
        }
        assertThat(timedOut.get()).as("all four were inside the step at once").isZero();
        for (Ids ids : mine) {
            assertThat(repo.find(ids.saga).orElseThrow().state()).isEqualTo(SagaState.CONFIRMED);
            assertThat(log(ids.saga).stream().filter(l -> l.equals("FORWARD HOLD_INVENTORY SUCCEEDED")).count()).isEqualTo(1);
        }
    }

    // --- the database guards ---

    @Test
    void theStepLogIsAppendOnly() {
        Ids ids = newSaga(0, 1000);
        orchestrator.advance(ids.saga);
        assertThatThrownBy(() -> jdbc.sql("UPDATE saga_step_log SET outcome = 'SUCCEEDED' WHERE saga_id = :s")
                .param("s", ids.saga).update()).hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM saga_step_log WHERE saga_id = :s").param("s", ids.saga).update())
                .hasMessageContaining("append-only");
    }

    @Test
    void everyStateTheCodeKnowsTheDatabaseAcceptsAndNoOther() {
        Ids ids = newSaga(0, 1000);
        for (SagaState s : SagaState.values()) {
            jdbc.sql("UPDATE saga_instances SET state = :s WHERE id = :id").param("s", s.name()).param("id", ids.saga).update();
        }
        assertThatThrownBy(() -> jdbc.sql("UPDATE saga_instances SET state = 'FAILED' WHERE id = :id")
                .param("id", ids.saga).update()).hasMessageContaining("saga_state_known");
    }

    // --- helpers ---

    record Ids(UUID booking, UUID saga) {}

    Ids newSaga(long coins, long cashPaise) {
        UUID booking = UUID.randomUUID();
        UUID saga = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO bookings (id, user_id, status, fare_bucket_id, passenger_count, total_paise, coins_used, cash_paise, idempotency_key)
                VALUES (:id, :user, 'PENDING', :bucket, 1, :total, :coins, :cash, :key)""")
                .param("id", booking).param("user", UUID.randomUUID()).param("bucket", bucket)
                .param("total", cashPaise + coins * 100).param("coins", coins).param("cash", cashPaise)
                .param("key", UUID.randomUUID().toString()).update();
        jdbc.sql("""
                INSERT INTO saga_instances (id, booking_id, state, next_retry_at, context)
                VALUES (:id, :booking, 'STARTED', :now, CAST(:ctx AS JSONB))""")
                .param("id", saga).param("booking", booking).param("now", Timestamp.from(CLOCK.instant()))
                .param("ctx", "{\"coins\":" + coins + ",\"cash_paise\":" + cashPaise + "}").update();
        return new Ids(booking, saga);
    }

    List<String> log(UUID saga) {
        return jdbc.sql("SELECT direction || ' ' || step || ' ' || outcome FROM saga_step_log WHERE saga_id = :s ORDER BY id")
                .param("s", saga).query(String.class).list();
    }

    String bookingStatus(UUID booking) {
        return jdbc.sql("SELECT status FROM bookings WHERE id = :b").param("b", booking).query(String.class).single();
    }

    String failureReason(UUID booking) {
        return jdbc.sql("SELECT failure_reason FROM bookings WHERE id = :b").param("b", booking).query(String.class).single();
    }

    static void sleep(long ms) {
        if (ms <= 0) {
            return;
        }
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
