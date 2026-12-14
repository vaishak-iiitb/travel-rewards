package com.travelrewards.booking.saga.steps;

import com.travelrewards.booking.clients.PaymentClient;
import com.travelrewards.booking.clients.RemoteResult;
import com.travelrewards.booking.saga.BookingStep;
import com.travelrewards.booking.saga.SagaContext;
import com.travelrewards.booking.saga.SagaStep;
import com.travelrewards.booking.saga.StepResult;

/**
 * Cancellation (S27), first: refund the captured payment in full. Retried until it succeeds, with the
 * same Idempotency-Key every time, so a refund whose answer was lost is replayed, not repeated. A
 * refusal (PAYMENT_NOT_REFUNDABLE) cannot fix itself: the saga keeps retrying and shows up in
 * booking.saga.stuck for an operator.
 */
public class RefundPaymentStep implements SagaStep {

    private final PaymentClient payments;

    public RefundPaymentStep(PaymentClient payments) {
        this.payments = payments;
    }

    @Override
    public BookingStep id() {
        return BookingStep.REFUND_PAYMENT;
    }

    @Override
    public boolean applies(SagaContext ctx) {
        return ctx.getLong("cash_paise") > 0;
    }

    @Override
    public StepResult execute(SagaContext ctx) {
        return switch (payments.refund(ctx.getUuid("payment_id"), ctx.idempotencyKey("refund-payment"))) {
            case RemoteResult.Ok<PaymentClient.Payment> ok when "REFUNDED".equals(ok.value().status()) -> StepResult.done();
            case RemoteResult.Ok<PaymentClient.Payment> ok -> new StepResult.Retry("refund answered " + ok.value().status());
            case RemoteResult.Rejected<PaymentClient.Payment> r -> new StepResult.Failed("PAYMENT_NOT_REFUNDED: " + r.errorCode());
            case RemoteResult.Unavailable<PaymentClient.Payment> u -> new StepResult.Retry(u.reason());
        };
    }
}
