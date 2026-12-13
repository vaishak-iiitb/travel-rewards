package com.travelrewards.booking.saga.steps;

import com.travelrewards.booking.inventory.HoldService;
import com.travelrewards.booking.saga.BookingStep;
import com.travelrewards.booking.saga.SagaContext;
import com.travelrewards.booking.saga.SagaStep;
import com.travelrewards.booking.saga.StepResult;

/**
 * Cancellation (S27), last: the confirmed hold becomes CANCELLED and its seats go back on sale, in one
 * local transaction. A re-run finds no CONFIRMED hold and does nothing. Last, so the seats are only
 * resold once the money has gone back.
 */
public class ReleaseSeatsStep implements SagaStep {

    private final HoldService holds;

    public ReleaseSeatsStep(HoldService holds) {
        this.holds = holds;
    }

    @Override
    public BookingStep id() {
        return BookingStep.RELEASE_SEATS;
    }

    @Override
    public StepResult execute(SagaContext ctx) {
        holds.cancelConfirmed(ctx.bookingId());
        return StepResult.done();
    }
}
