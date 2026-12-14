package com.travelrewards.booking.saga.steps;

import com.travelrewards.booking.clients.RemoteResult;
import com.travelrewards.booking.clients.RewardsClient;
import com.travelrewards.booking.saga.BookingStep;
import com.travelrewards.booking.saga.SagaContext;
import com.travelrewards.booking.saga.SagaStep;
import com.travelrewards.booking.saga.StepResult;

/**
 * S6, after the pivot: turn the coin reservation into a redemption. Retried until it succeeds; it has
 * no compensation (the ticket exists). Committing an already committed reservation is a no-op in
 * rewards, so a replay is harmless.
 *
 * <p>A reservation that expired before this ran (rewards down for longer than the reservation TTL)
 * is refused with RESERVATION_EXPIRED. That cannot fix itself: the saga keeps retrying with capped
 * backoff and shows up in booking.saga.stuck for an operator (notes/saga-recovery.md).
 */
public class CommitCoinsStep implements SagaStep {

    private final RewardsClient rewards;

    public CommitCoinsStep(RewardsClient rewards) {
        this.rewards = rewards;
    }

    @Override
    public BookingStep id() {
        return BookingStep.COMMIT_COINS;
    }

    @Override
    public boolean applies(SagaContext ctx) {
        return ctx.getLong("coins") > 0;
    }

    @Override
    public StepResult execute(SagaContext ctx) {
        return switch (rewards.commit(ctx.getUuid("reservation_id"), ctx.idempotencyKey("commit-coins"))) {
            case RemoteResult.Ok<RewardsClient.Reservation> ok -> StepResult.done();
            case RemoteResult.Rejected<RewardsClient.Reservation> r ->
                    new StepResult.Failed("COINS_NOT_COMMITTED: " + r.errorCode()); // post-pivot: retried, never compensated
            case RemoteResult.Unavailable<RewardsClient.Reservation> u -> new StepResult.Retry(u.reason());
        };
    }
}
