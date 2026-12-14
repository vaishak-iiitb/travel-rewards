package com.travelrewards.booking.saga.steps;

import com.travelrewards.booking.clients.PaymentClient;
import com.travelrewards.booking.clients.RemoteResult;
import com.travelrewards.booking.inventory.HoldService;
import com.travelrewards.booking.saga.BookingStep;
import com.travelrewards.booking.saga.SagaContext;
import com.travelrewards.booking.saga.SagaStep;
import com.travelrewards.booking.saga.StepResult;
import java.time.Duration;
import java.util.Map;

/**
 * S4: authorize the cash part (TCC try at the card gateway). merchant_ref = booking id. First the
 * hold is extended (up to its hard cap, ADR-18) so the seats cannot lapse while the gateway thinks;
 * if the hold is already gone there is no point authorizing at all.
 */
public class AuthorizePaymentStep implements SagaStep {

    private final PaymentClient payments;
    private final HoldService holds;
    private final Duration extendHoldBy;

    public AuthorizePaymentStep(PaymentClient payments, HoldService holds, Duration extendHoldBy) {
        this.payments = payments;
        this.holds = holds;
        this.extendHoldBy = extendHoldBy;
    }

    @Override
    public BookingStep id() {
        return BookingStep.AUTHORIZE_PAYMENT;
    }

    @Override
    public boolean applies(SagaContext ctx) {
        return ctx.getLong("cash_paise") > 0;
    }

    @Override
    public StepResult execute(SagaContext ctx) {
        if (holds.extend(ctx.getUuid("hold_id"), extendHoldBy).isEmpty()) {
            return new StepResult.Failed("HOLD_EXPIRED");
        }
        return switch (payments.authorize(ctx.bookingId().toString(), ctx.getLong("cash_paise"), ctx.getString("card_token"),
                ctx.idempotencyKey("authorize-payment"))) {
            case RemoteResult.Ok<PaymentClient.Payment> ok when "DECLINED".equals(ok.value().status()) ->
                    new StepResult.Failed("PAYMENT_DECLINED: " + ok.value().declineCode());
            case RemoteResult.Ok<PaymentClient.Payment> ok ->
                    StepResult.done(Map.of("payment_id", ok.value().paymentId().toString()));
            case RemoteResult.Rejected<PaymentClient.Payment> r -> new StepResult.Failed("PAYMENT_" + r.errorCode());
            case RemoteResult.Unavailable<PaymentClient.Payment> u -> new StepResult.Retry(u.reason());
        };
    }

    /** Void by reference: succeeds whether or not an authorization exists, and blocks a late one (S14 tombstone). */
    @Override
    public StepResult compensate(SagaContext ctx) {
        return switch (payments.voidByReference(ctx.bookingId().toString(), ctx.idempotencyKey("void-payment"))) {
            case RemoteResult.Ok<PaymentClient.Voided> ok -> StepResult.done(Map.of("payment_void", ok.value().outcome()));
            case RemoteResult.Rejected<PaymentClient.Voided> r -> new StepResult.Failed("void refused: " + r.status() + " " + r.errorCode());
            case RemoteResult.Unavailable<PaymentClient.Voided> u -> new StepResult.Retry(u.reason());
        };
    }
}
