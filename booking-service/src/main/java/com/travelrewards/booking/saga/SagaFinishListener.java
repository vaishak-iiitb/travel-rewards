package com.travelrewards.booking.saga;

import java.time.Instant;
import java.util.Map;

/**
 * Called inside the transaction that records a terminal state (CONFIRMED or COMPENSATED), and only
 * when that transaction actually moved the booking out of PENDING. That is at most once per booking,
 * so whatever it writes (S22: the outbox event) commits with the outcome, or not at all.
 */
@FunctionalInterface
public interface SagaFinishListener {

    SagaFinishListener NONE = (saga, terminal, context, at) -> {};

    void finished(Saga saga, SagaState terminal, Map<String, Object> context, Instant at);
}
