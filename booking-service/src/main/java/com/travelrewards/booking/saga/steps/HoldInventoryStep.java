package com.travelrewards.booking.saga.steps;

import com.travelrewards.booking.inventory.Hold;
import com.travelrewards.booking.inventory.HoldService;
import com.travelrewards.booking.inventory.HoldStatus;
import com.travelrewards.booking.saga.BookingStep;
import com.travelrewards.booking.saga.SagaContext;
import com.travelrewards.booking.saga.SagaStep;
import com.travelrewards.booking.saga.StepResult;
import com.travelrewards.commons.error.ConflictException;
import java.util.Map;
import java.util.Optional;

/** S1/S2: take the seats (local, one transaction). Idempotent per booking via UNIQUE(holds.booking_id). */
public class HoldInventoryStep implements SagaStep {

    private final HoldService holds;

    public HoldInventoryStep(HoldService holds) {
        this.holds = holds;
    }

    @Override
    public BookingStep id() {
        return BookingStep.HOLD_INVENTORY;
    }

    @Override
    public StepResult execute(SagaContext ctx) {
        Hold hold;
        try {
            hold = holds.create(ctx.bookingId(), ctx.getUuid("fare_bucket_id"), (int) ctx.getLong("quantity"));
        } catch (ConflictException e) {
            return new StepResult.Failed(e.errorCode()); // SOLD_OUT; HOLD_CONFLICT cannot happen for a saga's own booking
        }
        if (hold.status() != HoldStatus.ACTIVE && hold.status() != HoldStatus.CONFIRMED) {
            // a re-run long after the first attempt: the hold already lapsed
            return new StepResult.Failed("HOLD_" + hold.status());
        }
        return StepResult.done(Map.of("hold_id", hold.id().toString()));
    }

    /** Release the booking's hold if it is still ACTIVE; nothing to do if there is none or it already ended. */
    @Override
    public StepResult compensate(SagaContext ctx) {
        Optional<Hold> hold = holds.findByBooking(ctx.bookingId());
        hold.ifPresent(h -> holds.release(h.id()));
        return StepResult.done();
    }
}
