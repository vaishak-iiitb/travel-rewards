package com.travelrewards.payment.domain;

/**
 * The payment state machine as a pure function: no I/O, every pair is covered by a test.
 *
 * <ul>
 *   <li>APPLY: legal transition, write it.</li>
 *   <li>NOOP: already in the state the caller wants (a retried capture, a second void): success,
 *       nothing changes. This makes the operations idempotent by state, on top of the key.</li>
 *   <li>ILLEGAL: the caller must do something else (refund a captured payment instead of voiding).</li>
 * </ul>
 * Voiding a DECLINED payment is a NOOP: there is no hold to release, and compensation must
 * succeed whenever there is nothing left to undo.
 */
public final class PaymentTransitions {

    public enum Operation { CAPTURE, VOID, REFUND }

    public enum Kind { APPLY, NOOP, ILLEGAL }

    public record Decision(Kind kind, PaymentStatus next) {
        static Decision apply(PaymentStatus next) { return new Decision(Kind.APPLY, next); }
        static Decision noop(PaymentStatus current) { return new Decision(Kind.NOOP, current); }
        static Decision illegal(PaymentStatus current) { return new Decision(Kind.ILLEGAL, current); }
    }

    private PaymentTransitions() {}

    public static Decision decide(PaymentStatus current, Operation op) {
        return switch (op) {
            case CAPTURE -> switch (current) {
                case AUTHORIZED -> Decision.apply(PaymentStatus.CAPTURED);
                case CAPTURED -> Decision.noop(current);
                case VOIDED, REFUNDED, DECLINED -> Decision.illegal(current);
            };
            case VOID -> switch (current) {
                case AUTHORIZED -> Decision.apply(PaymentStatus.VOIDED);
                case VOIDED, DECLINED -> Decision.noop(current);
                case CAPTURED, REFUNDED -> Decision.illegal(current);
            };
            case REFUND -> switch (current) {
                case CAPTURED -> Decision.apply(PaymentStatus.REFUNDED);
                case REFUNDED -> Decision.noop(current);
                case AUTHORIZED, VOIDED, DECLINED -> Decision.illegal(current);
            };
        };
    }
}
