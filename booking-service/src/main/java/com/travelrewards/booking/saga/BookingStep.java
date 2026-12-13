package com.travelrewards.booking.saga;

import java.util.Arrays;
import java.util.List;

/**
 * The booking saga's steps, in forward order (ADR-15), followed by the cancellation steps (S27), which
 * only run, in their own order, after a CONFIRMED booking is cancelled.
 */
public enum BookingStep {
    HOLD_INVENTORY(StepKind.COMPENSABLE),
    RESERVE_COINS(StepKind.COMPENSABLE),     // skipped when the booking uses no coins
    AUTHORIZE_PAYMENT(StepKind.COMPENSABLE), // skipped when there is nothing to pay in cash
    ISSUE_TICKET(StepKind.PIVOT),
    COMMIT_COINS(StepKind.RETRIABLE),
    CAPTURE_PAYMENT(StepKind.RETRIABLE),
    REFUND_PAYMENT(StepKind.CANCEL),         // skipped when nothing was paid in cash
    REFUND_COINS(StepKind.CANCEL),           // skipped when the booking used no coins
    RELEASE_SEATS(StepKind.CANCEL);

    private final StepKind kind;

    BookingStep(StepKind kind) {
        this.kind = kind;
    }

    public StepKind kind() {
        return kind;
    }

    /** The steps of the booking itself, in order (everything but the cancellation steps). */
    public static List<BookingStep> forward() {
        return Arrays.stream(values()).filter(s -> s.kind != StepKind.CANCEL).toList();
    }

    /** The cancellation steps, in order. */
    public static List<BookingStep> cancellation() {
        return Arrays.stream(values()).filter(s -> s.kind == StepKind.CANCEL).toList();
    }
}
