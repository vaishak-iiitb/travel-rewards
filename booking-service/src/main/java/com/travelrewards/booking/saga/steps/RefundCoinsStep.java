package com.travelrewards.booking.saga.steps;

import com.travelrewards.booking.clients.RemoteResult;
import com.travelrewards.booking.clients.RewardsClient;
import com.travelrewards.booking.saga.BookingStep;
import com.travelrewards.booking.saga.SagaContext;
import com.travelrewards.booking.saga.SagaStep;
import com.travelrewards.booking.saga.StepResult;

/**
 * Cancellation (S27), second: give the committed coins back (rewards reverses the redemption into the
 * lots it came from). By booking_ref, so it needs no reservation id; idempotent at rewards
 * (ALREADY_REFUNDED) and per Idempotency-Key. Retried until it succeeds.
 */
public class RefundCoinsStep implements SagaStep {

    private final RewardsClient rewards;

    public RefundCoinsStep(RewardsClient rewards) {
        this.rewards = rewards;
    }

    @Override
    public BookingStep id() {
        return BookingStep.REFUND_COINS;
    }

    @Override
    public boolean applies(SagaContext ctx) {
        return ctx.getLong("coins") > 0;
    }

    @Override
    public StepResult execute(SagaContext ctx) {
        return switch (rewards.refundByBookingRef(ctx.bookingId().toString(), ctx.idempotencyKey("refund-coins"))) {
            case RemoteResult.Ok<RewardsClient.Refund> ok -> StepResult.done();
            case RemoteResult.Rejected<RewardsClient.Refund> r -> new StepResult.Failed("COINS_NOT_REFUNDED: " + r.errorCode());
            case RemoteResult.Unavailable<RewardsClient.Refund> u -> new StepResult.Retry(u.reason());
        };
    }
}
