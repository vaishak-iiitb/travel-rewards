package com.travelrewards.booking.saga;

import com.travelrewards.booking.saga.SagaState.Direction;
import com.travelrewards.booking.saga.SagaTransitions.Event;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Drives booking sagas from the database, one step per call (ADR-15). State lives in saga_instances,
 * never in a stack frame, so any worker can pick up any saga after a crash.
 *
 * <p>One {@link #advance}:
 * <ol>
 *   <li><b>Claim</b> (one short transaction): bump {@code version} if it still matches and the saga is
 *       due, and push {@code next_retry_at} out by the lease; log STARTED. Of several concurrent
 *       workers exactly one claims, and the others go away.</li>
 *   <li><b>Run</b> the step, outside any transaction: steps call other services.</li>
 *   <li><b>Record</b> (one transaction): new state, attempt, next_retry_at and context, guarded by the
 *       claimed version, plus the step-log row and, on a terminal state, the booking's status. If the
 *       lease ran out and someone else claimed meanwhile, the record is refused: the step ran twice,
 *       which is safe only because every step is idempotent.</li>
 * </ol>
 *
 * <p>Failures: a definitive failure before the pivot starts compensation from the previous step; a
 * step whose retries run out (outcome unknown) is compensated too. After the pivot, while
 * compensating and while cancelling (S27), steps are retried with backoff until they succeed.
 */
public class SagaOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(SagaOrchestrator.class);

    public enum Outcome {
        /** Moved to a new state (possibly terminal). */
        ADVANCED,
        /** The step will be tried again at next_retry_at. */
        RETRY_SCHEDULED,
        /** Not due yet, already terminal, unknown, or another worker has it. */
        NOTHING_TO_DO,
        /** This worker's claim was lost before it could record (lease ran out). */
        LOST
    }

    private final SagaRepository sagas;
    private final Map<BookingStep, SagaStep> steps;
    private final SagaBackoff backoff;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final Duration lease;
    private final int maxAttemptsBeforeCompensating;
    private final MeterRegistry meters;
    private final SagaFinishListener onFinish;

    public SagaOrchestrator(SagaRepository sagas, List<SagaStep> steps, SagaBackoff backoff, Clock clock,
                            DataSource dataSource, Duration lease, int maxAttemptsBeforeCompensating, MeterRegistry meters) {
        this(sagas, steps, backoff, clock, dataSource, lease, maxAttemptsBeforeCompensating, meters, SagaFinishListener.NONE);
    }

    public SagaOrchestrator(SagaRepository sagas, List<SagaStep> steps, SagaBackoff backoff, Clock clock,
                            DataSource dataSource, Duration lease, int maxAttemptsBeforeCompensating, MeterRegistry meters,
                            SagaFinishListener onFinish) {
        this.sagas = sagas;
        this.steps = new EnumMap<>(BookingStep.class);
        for (SagaStep s : steps) {
            this.steps.put(s.id(), s);
        }
        for (BookingStep id : BookingStep.values()) {
            if (!this.steps.containsKey(id)) {
                throw new IllegalArgumentException("no SagaStep for " + id);
            }
        }
        this.backoff = backoff;
        this.clock = clock;
        this.tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        this.lease = lease;
        this.maxAttemptsBeforeCompensating = maxAttemptsBeforeCompensating;
        this.meters = meters;
        this.onFinish = onFinish;
    }

    public Outcome advance(UUID sagaId) {
        MDC.put("sagaId", sagaId.toString());
        try {
            return advanceLogged(sagaId);
        } finally {
            MDC.remove("sagaId");
            MDC.remove("bookingId");
        }
    }

    private Outcome advanceLogged(UUID sagaId) {
        Saga saga = sagas.find(sagaId).orElse(null);
        Instant now = clock.instant();
        if (saga == null || saga.state().terminal() || saga.nextRetryAt().isAfter(now)) {
            return Outcome.NOTHING_TO_DO;
        }
        MDC.put("bookingId", saga.bookingId().toString());
        BookingStep stepId = saga.state().step().orElseThrow();
        Direction direction = saga.state().direction();
        boolean claimed = Boolean.TRUE.equals(tx.execute(status -> {
            if (!sagas.claim(sagaId, saga.version(), now, now.plus(lease))) {
                return false;
            }
            sagas.log(sagaId, stepId, direction, "STARTED", "attempt " + (saga.attempt() + 1), now);
            return true;
        }));
        if (!claimed) {
            return Outcome.NOTHING_TO_DO;
        }
        long claimedVersion = saga.version() + 1;

        SagaStep step = steps.get(stepId);
        SagaContext ctx = new SagaContext(sagaId, saga.bookingId(), saga.attempt() + 1, saga.context());
        boolean applies = step.applies(ctx);
        long started = System.nanoTime();
        StepResult result = applies ? run(step, direction, ctx) : StepResult.done();
        String resultTag = applies ? result.getClass().getSimpleName().toLowerCase() : "skipped";
        meters.counter("booking.saga.step", "step", stepId.name(), "direction", direction.name(), "result", resultTag).increment();
        if (applies) {
            Timer.builder("booking.saga.step.duration").description("time a saga step took, including remote calls and retries")
                    .tags("step", stepId.name(), "direction", direction.name(), "result", resultTag)
                    .register(meters).record(Duration.ofNanos(System.nanoTime() - started));
        }

        Decision d = decide(saga, stepId, direction, result, applies);
        Instant at = clock.instant();
        boolean recorded = Boolean.TRUE.equals(tx.execute(status -> {
            if (!sagas.record(sagaId, claimedVersion, d.state, d.attempt, d.nextRetryAt(at), d.context, at)) {
                status.setRollbackOnly();
                return false;
            }
            sagas.log(sagaId, stepId, direction, d.logOutcome, d.detail, at);
            boolean finished = false;
            if (d.state == SagaState.CONFIRMED) {
                finished = sagas.finishBooking(saga.bookingId(), "CONFIRMED", null, at);
            } else if (d.state == SagaState.COMPENSATED) {
                finished = sagas.finishBooking(saga.bookingId(), "FAILED", (String) d.context.get("failure_reason"), at);
            } else if (d.state == SagaState.CANCELLED) {
                finished = sagas.finishCancellation(saga.bookingId(), at);
            }
            if (finished) {
                onFinish.finished(saga, d.state, d.context, at);
            }
            return true;
        }));
        if (!recorded) {
            log.warn("saga {}: claim lost while running {} {}; the step ran again elsewhere (idempotent)",
                    sagaId, direction, stepId);
            return Outcome.LOST;
        }
        if (d.state.terminal()) {
            meters.counter("booking.saga.finished", "state", d.state.name()).increment();
        }
        return d.state == saga.state() ? Outcome.RETRY_SCHEDULED : Outcome.ADVANCED;
    }

    /** Advances until the saga is terminal or waiting (retry, lease, lost); returns the state it is left in. */
    public SagaState runUntilWaiting(UUID sagaId, int maxSteps) {
        for (int i = 0; i < maxSteps && advance(sagaId) == Outcome.ADVANCED; i++) {
            // keep going while each step moves the saga on
        }
        return sagas.find(sagaId).map(Saga::state).orElseThrow();
    }

    private static StepResult run(SagaStep step, Direction direction, SagaContext ctx) {
        try {
            StepResult r = direction == Direction.COMPENSATE ? step.compensate(ctx) : step.execute(ctx);
            return r == null ? new StepResult.Retry("step returned null") : r;
        } catch (RuntimeException e) {
            return new StepResult.Retry(e.toString());
        }
    }

    private record Decision(SagaState state, int attempt, Duration delay, Map<String, Object> context,
                            String logOutcome, String detail) {
        Instant nextRetryAt(Instant at) {
            return at.plus(delay);
        }
    }

    private Decision decide(Saga saga, BookingStep stepId, Direction direction, StepResult result, boolean applied) {
        Map<String, Object> ctx = new HashMap<>(saga.context());
        boolean compensable = direction == Direction.FORWARD && stepId.kind() == StepKind.COMPENSABLE;
        switch (result) {
            case StepResult.Done done -> {
                ctx.putAll(done.context());
                return new Decision(SagaTransitions.next(saga.state(), Event.DONE), 0, Duration.ZERO, ctx,
                        applied ? "SUCCEEDED" : "SKIPPED", null);
            }
            case StepResult.Failed failed when direction == Direction.FORWARD && stepId.kind() != StepKind.RETRIABLE -> {
                ctx.putIfAbsent("failure_reason", failed.reason());
                return new Decision(SagaTransitions.next(saga.state(), Event.FAILED), 0, Duration.ZERO, ctx,
                        "FAILED", failed.reason());
            }
            case StepResult.Retry retry when compensable && saga.attempt() + 1 >= maxAttemptsBeforeCompensating -> {
                ctx.putIfAbsent("failure_reason", stepId + " gave up after " + (saga.attempt() + 1) + " attempts: " + retry.reason());
                return new Decision(SagaTransitions.next(saga.state(), Event.EXHAUSTED), 0, Duration.ZERO, ctx,
                        "FAILED", "gave up after " + (saga.attempt() + 1) + " attempts: " + retry.reason());
            }
            default -> {
                // Retry, or a Failed that cannot change the saga's course (after the pivot, or while
                // compensating): keep the state, try the same step again later.
                String reason = result instanceof StepResult.Retry r ? r.reason() : ((StepResult.Failed) result).reason();
                int attempt = saga.attempt() + 1;
                return new Decision(saga.state(), attempt, backoff.delay(attempt), ctx, "RETRYING", reason);
            }
        }
    }
}
