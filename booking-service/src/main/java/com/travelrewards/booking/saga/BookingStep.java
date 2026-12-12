package com.travelrewards.booking.saga;

/** The booking saga's steps, in forward order (ADR-15). */
public enum BookingStep {
    HOLD_INVENTORY(StepKind.COMPENSABLE),
    RESERVE_COINS(StepKind.COMPENSABLE),     // skipped when the booking uses no coins
    AUTHORIZE_PAYMENT(StepKind.COMPENSABLE), // skipped when there is nothing to pay in cash
    ISSUE_TICKET(StepKind.PIVOT),
    COMMIT_COINS(StepKind.RETRIABLE),
    CAPTURE_PAYMENT(StepKind.RETRIABLE);

    private final StepKind kind;

    BookingStep(StepKind kind) {
        this.kind = kind;
    }

    public StepKind kind() {
        return kind;
    }
}
