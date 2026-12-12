package com.travelrewards.booking.saga.steps;

import com.travelrewards.booking.clients.PaymentClient;
import com.travelrewards.booking.clients.RemoteResult;
import com.travelrewards.booking.saga.BookingStep;
import com.travelrewards.booking.saga.SagaContext;
import com.travelrewards.booking.saga.SagaStep;
import com.travelrewards.booking.saga.StepResult;

/**
 * S7, after the pivot: capture the authorization. Retried until it succeeds (same Idempotency-Key on
 * every attempt, so a capture whose response was lost is replayed, not repeated). The simulator's
 * authorizations live 7 days, far beyond any retry schedule here; one that still expired is refused
 * (AUTHORIZATION_EXPIRED) and leaves the saga stuck for an operator.
 */
public class CapturePaymentStep implements SagaStep {

    private final PaymentClient payments;

    public CapturePaymentStep(PaymentClient payments) {
        this.payments = payments;
    }

    @Override
    public BookingStep id() {
        return BookingStep.CAPTURE_PAYMENT;
    }

    @Override
    public boolean applies(SagaContext ctx) {
        return ctx.getLong("cash_paise") > 0;
    }

    @Override
    public StepResult execute(SagaContext ctx) {
        return switch (payments.capture(ctx.getUuid("payment_id"), ctx.idempotencyKey("capture-payment"))) {
            case RemoteResult.Ok<PaymentClient.Payment> ok when "CAPTURED".equals(ok.value().status()) -> StepResult.done();
            case RemoteResult.Ok<PaymentClient.Payment> ok -> new StepResult.Retry("capture answered " + ok.value().status());
            case RemoteResult.Rejected<PaymentClient.Payment> r -> new StepResult.Failed("PAYMENT_NOT_CAPTURED: " + r.errorCode());
            case RemoteResult.Unavailable<PaymentClient.Payment> u -> new StepResult.Retry(u.reason());
        };
    }
}
