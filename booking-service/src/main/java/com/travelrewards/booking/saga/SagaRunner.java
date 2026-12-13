package com.travelrewards.booking.saga;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;

/**
 * The recovery loop: finds due sagas (new ones, retries whose backoff has passed, and ones whose
 * worker died mid-step so their lease ran out) and drives each as far as it will go. Safe to run on
 * every instance at once: the claim lets one worker per saga through.
 *
 * <p>With a worker pool the due sagas of one run are driven in parallel and the run waits for all of
 * them, so the schedule's fixed delay still separates runs. Correctness does not depend on the pool:
 * two workers on one saga are already serialised by the version+lease claim. Without a pool (or with
 * one thread) it is the original serial loop, which S26 measured as the overflow bottleneck.
 */
public class SagaRunner {

    private static final Logger log = LoggerFactory.getLogger(SagaRunner.class);

    private final SagaRepository sagas;
    private final SagaOrchestrator orchestrator;
    private final Clock clock;
    private final ExecutorService workers;

    public SagaRunner(SagaRepository sagas, SagaOrchestrator orchestrator, Clock clock) {
        this(sagas, orchestrator, clock, null);
    }

    /** @param workers drives due sagas in parallel; null = one at a time on the caller's thread */
    public SagaRunner(SagaRepository sagas, SagaOrchestrator orchestrator, Clock clock, ExecutorService workers) {
        this.sagas = sagas;
        this.orchestrator = orchestrator;
        this.clock = clock;
        this.workers = workers;
    }

    /** @return how many due sagas were picked up */
    public int runDue(int limit, int maxStepsPerSaga) {
        var due = sagas.due(clock.instant(), limit);
        if (workers == null || due.size() <= 1) {
            for (UUID id : due) {
                orchestrator.runUntilWaiting(id, maxStepsPerSaga);
            }
            return due.size();
        }
        List<Future<?>> running = new ArrayList<>(due.size());
        for (UUID id : due) {
            running.add(workers.submit(() -> orchestrator.runUntilWaiting(id, maxStepsPerSaga)));
        }
        for (Future<?> f : running) {
            try {
                f.get();
            } catch (ExecutionException e) {
                // one saga's failure must not stop the others; it stays due and the next run retries it
                log.warn("saga run failed; it will be retried: {}", e.getCause().toString());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return due.size();
    }
}
