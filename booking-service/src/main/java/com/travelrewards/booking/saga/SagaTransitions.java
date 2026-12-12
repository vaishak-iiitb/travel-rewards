package com.travelrewards.booking.saga;

/**
 * The saga's legal moves, as a pure function (no I/O, table-tested). The orchestrator turns a step
 * result into one of three events; anything else (a failure after the pivot, a failed compensation)
 * is not a transition: the orchestrator retries the same step instead.
 */
public final class SagaTransitions {

    public enum Event {
        /** The step succeeded (or did not apply, e.g. no coins to reserve). */
        DONE,
        /** The step definitively did not happen (declined, sold out, not enough coins). */
        FAILED,
        /** Retries ran out with the outcome unknown: the step may have happened. */
        EXHAUSTED
    }

    private SagaTransitions() {}

    public static SagaState next(SagaState state, Event event) {
        if (state.terminal()) {
            throw illegal(state, event);
        }
        BookingStep step = state.step().orElseThrow();
        if (state.direction() == SagaState.Direction.COMPENSATE) {
            if (event != Event.DONE) {
                throw illegal(state, event); // compensations are retried until they succeed
            }
            return compensateFrom(step.ordinal() - 1);
        }
        return switch (event) {
            case DONE -> step.ordinal() + 1 < BookingStep.values().length
                    ? SagaState.runningForward(BookingStep.values()[step.ordinal() + 1])
                    : SagaState.CONFIRMED;
            case FAILED -> {
                if (step.kind() == StepKind.RETRIABLE) {
                    throw illegal(state, event); // past the pivot there is no going back
                }
                yield compensateFrom(step.ordinal() - 1); // this step had no effect: undo the ones before it
            }
            case EXHAUSTED -> {
                if (step.kind() != StepKind.COMPENSABLE) {
                    throw illegal(state, event); // the pivot and later steps retry without limit
                }
                yield compensateFrom(step.ordinal()); // it may have happened: undo it too
            }
        };
    }

    /** The compensating state for the latest compensable step at or before {@code index}, else COMPENSATED. */
    static SagaState compensateFrom(int index) {
        for (int i = index; i >= 0; i--) {
            BookingStep s = BookingStep.values()[i];
            if (s.kind() == StepKind.COMPENSABLE) {
                return SagaState.undoing(s);
            }
        }
        return SagaState.COMPENSATED;
    }

    private static IllegalStateException illegal(SagaState state, Event event) {
        return new IllegalStateException("No saga transition from " + state + " on " + event);
    }
}
