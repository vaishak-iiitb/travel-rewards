package com.travelrewards.booking.saga;

/**
 * One step of the booking saga. Both directions must be idempotent: a step can be run again after a
 * crash, a lost race or an ambiguous timeout, and must then have the same effect as running once
 * (remote calls reuse an idempotency key derived from the saga). {@code compensate} must also
 * succeed when the forward action never happened.
 */
public interface SagaStep {

    BookingStep id();

    /** False when the step has nothing to do for this booking (no coins, no cash); it is then skipped both ways. */
    default boolean applies(SagaContext ctx) {
        return true;
    }

    StepResult execute(SagaContext ctx);

    /** Only called for COMPENSABLE steps. */
    default StepResult compensate(SagaContext ctx) {
        throw new UnsupportedOperationException(id() + " is not compensable");
    }
}
