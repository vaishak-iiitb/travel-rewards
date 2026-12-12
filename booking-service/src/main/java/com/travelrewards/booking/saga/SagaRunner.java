package com.travelrewards.booking.saga;

import java.time.Clock;
import java.util.UUID;

/**
 * The recovery loop: finds due sagas (new ones, retries whose backoff has passed, and ones whose
 * worker died mid-step so their lease ran out) and drives each as far as it will go. Safe to run on
 * every instance at once: the claim lets one worker per saga through.
 */
public class SagaRunner {

    private final SagaRepository sagas;
    private final SagaOrchestrator orchestrator;
    private final Clock clock;

    public SagaRunner(SagaRepository sagas, SagaOrchestrator orchestrator, Clock clock) {
        this.sagas = sagas;
        this.orchestrator = orchestrator;
        this.clock = clock;
    }

    /** @return how many due sagas were picked up */
    public int runDue(int limit, int maxStepsPerSaga) {
        var due = sagas.due(clock.instant(), limit);
        for (UUID id : due) {
            orchestrator.runUntilWaiting(id, maxStepsPerSaga);
        }
        return due.size();
    }
}
