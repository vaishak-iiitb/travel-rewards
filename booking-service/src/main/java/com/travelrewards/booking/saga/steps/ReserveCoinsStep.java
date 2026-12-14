package com.travelrewards.booking.saga.steps;

import com.travelrewards.booking.clients.RemoteResult;
import com.travelrewards.booking.clients.RewardsClient;
import com.travelrewards.booking.saga.BookingStep;
import com.travelrewards.booking.saga.SagaContext;
import com.travelrewards.booking.saga.SagaStep;
import com.travelrewards.booking.saga.StepResult;
import java.util.Map;

/**
 * S3: reserve the booking's coins at rewards (TCC try). booking_ref = booking id, so a retry with a
 * new key still finds the same reservation. The reservation lives for an hour: it must outlast the
 * hold's 15-minute hard cap, because coins reserved before the pivot are committed after it.
 */
public class ReserveCoinsStep implements SagaStep {

    static final int RESERVATION_TTL_SECONDS = 3600;

    private final RewardsClient rewards;

    public ReserveCoinsStep(RewardsClient rewards) {
        this.rewards = rewards;
    }

    @Override
    public BookingStep id() {
        return BookingStep.RESERVE_COINS;
    }

    @Override
    public boolean applies(SagaContext ctx) {
        return ctx.getLong("coins") > 0;
    }

    @Override
    public StepResult execute(SagaContext ctx) {
        return switch (rewards.reserve(ctx.getUuid("user_id"), ctx.getLong("coins"), ctx.bookingId().toString(),
                RESERVATION_TTL_SECONDS, ctx.idempotencyKey("reserve-coins"))) {
            case RemoteResult.Ok<RewardsClient.Reservation> ok ->
                    StepResult.done(Map.of("reservation_id", ok.value().reservationId().toString()));
            case RemoteResult.Rejected<RewardsClient.Reservation> r -> new StepResult.Failed(
                    "INSUFFICIENT_BALANCE".equals(r.errorCode()) ? "INSUFFICIENT_COINS" : "COINS_" + r.errorCode());
            case RemoteResult.Unavailable<RewardsClient.Reservation> u -> new StepResult.Retry(u.reason());
        };
    }

    /** Release by booking_ref: works whether or not the reserve happened, and leaves a tombstone if it did not. */
    @Override
    public StepResult compensate(SagaContext ctx) {
        return switch (rewards.releaseByBookingRef(ctx.bookingId().toString(), ctx.idempotencyKey("release-coins"))) {
            case RemoteResult.Ok<RewardsClient.Release> ok -> StepResult.done(Map.of("coins_release", ok.value().outcome()));
            case RemoteResult.Rejected<RewardsClient.Release> r -> new StepResult.Failed("release refused: " + r.status() + " " + r.errorCode());
            case RemoteResult.Unavailable<RewardsClient.Release> u -> new StepResult.Retry(u.reason());
        };
    }
}
