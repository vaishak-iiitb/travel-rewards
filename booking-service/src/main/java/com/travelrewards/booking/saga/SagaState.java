package com.travelrewards.booking.saga;

import java.util.Optional;

/**
 * Where a booking saga stands. Forward states name what has been done so far, and therefore which
 * step runs next ("past the coins step" even when that step was skipped). Compensating states name
 * the step being undone. CONFIRMED and COMPENSATED are terminal; the booking becomes CONFIRMED or
 * FAILED in the same transaction that reaches them.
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
    COMPENSATED(null, null);

    public enum Direction { FORWARD, COMPENSATE }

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
