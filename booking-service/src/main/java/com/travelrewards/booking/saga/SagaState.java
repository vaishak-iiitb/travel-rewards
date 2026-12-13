package com.travelrewards.booking.saga;

import java.util.Optional;

/**
 * Where a booking saga stands. Forward states name what has been done so far, and therefore which
 * step runs next ("past the coins step" even when that step was skipped). Compensating states name
 * the step being undone. CONFIRMED and COMPENSATED are terminal; the booking becomes CONFIRMED or
 * FAILED in the same transaction that reaches them. Cancelling states (S27) name the cancellation step
 * that runs next; a CONFIRMED saga is re-opened into the first of them when the user cancels, and
 * CANCELLED is terminal (the booking becomes CANCELLED with it).
 */
public enum SagaState {
    STARTED(BookingStep.HOLD_INVENTORY, Direction.FORWARD),
    INVENTORY_HELD(BookingStep.RESERVE_COINS, Direction.FORWARD),
    COINS_RESERVED(BookingStep.AUTHORIZE_PAYMENT, Direction.FORWARD),
    PAYMENT_AUTHORIZED(BookingStep.ISSUE_TICKET, Direction.FORWARD),
    TICKETED(BookingStep.COMMIT_COINS, Direction.FORWARD),
    COINS_COMMITTED(BookingStep.CAPTURE_PAYMENT, Direction.FORWARD),
    CONFIRMED(null, null),

    COMPENSATING_PAYMENT(BookingStep.AUTHORIZE_PAYMENT, Direction.COMPENSATE),
    COMPENSATING_COINS(BookingStep.RESERVE_COINS, Direction.COMPENSATE),
    COMPENSATING_INVENTORY(BookingStep.HOLD_INVENTORY, Direction.COMPENSATE),
    COMPENSATED(null, null),

    CANCELLING_PAYMENT(BookingStep.REFUND_PAYMENT, Direction.CANCEL),
    CANCELLING_COINS(BookingStep.REFUND_COINS, Direction.CANCEL),
    CANCELLING_INVENTORY(BookingStep.RELEASE_SEATS, Direction.CANCEL),
    CANCELLED(null, null);

    public enum Direction { FORWARD, COMPENSATE, CANCEL }

    private final BookingStep step;
    private final Direction direction;

    SagaState(BookingStep step, Direction direction) {
        this.step = step;
        this.direction = direction;
    }

    /** The step this state runs next (forward or compensating); empty when terminal. */
    public Optional<BookingStep> step() {
        return Optional.ofNullable(step);
    }

    public Direction direction() {
        return direction;
    }

    public boolean terminal() {
        return step == null;
    }

    /** The forward state whose next step is {@code step}. */
    static SagaState runningForward(BookingStep step) {
        for (SagaState s : values()) {
            if (s.step == step && s.direction == Direction.FORWARD) {
                return s;
            }
        }
        throw new IllegalArgumentException(step.name());
    }

    /** The cancelling state that runs {@code step}. Only CANCEL steps have one. */
    static SagaState cancelling(BookingStep step) {
        for (SagaState s : values()) {
            if (s.step == step && s.direction == Direction.CANCEL) {
                return s;
            }
        }
        throw new IllegalArgumentException(step.name() + " is not a cancellation step");
    }

    /** The compensating state that undoes {@code step}. Only COMPENSABLE steps have one. */
    static SagaState undoing(BookingStep step) {
        for (SagaState s : values()) {
            if (s.step == step && s.direction == Direction.COMPENSATE) {
                return s;
            }
        }
        throw new IllegalArgumentException(step.name() + " has no compensation");
    }
}
