package com.travelrewards.booking.saga;

import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Starts a new saga right after POST /api/bookings commits, so the happy path does not wait for the
 * next recovery tick. Purely an optimisation: if the pool is full, the service is shutting down or
 * the worker dies, the saga row is already due and {@link SagaRunner} picks it up.
 */
public class SagaKickoff {

    private static final Logger log = LoggerFactory.getLogger(SagaKickoff.class);

    private final SagaOrchestrator orchestrator;
    private final ExecutorService pool;
    private final int maxSteps;

    public SagaKickoff(SagaOrchestrator orchestrator, ExecutorService pool, int maxSteps) {
        this.orchestrator = orchestrator;
        this.pool = pool;
        this.maxSteps = maxSteps;
    }

    public void start(UUID sagaId) {
        try {
            pool.execute(() -> {
                try {
                    orchestrator.runUntilWaiting(sagaId, maxSteps);
                } catch (RuntimeException e) {
                    log.warn("saga {} kick-off stopped ({}); the recovery runner will resume it", sagaId, e.toString());
                }
            });
        } catch (RejectedExecutionException full) {
            log.debug("kick-off pool full; saga {} left to the recovery runner", sagaId);
        }
    }
}
