package com.travelrewards.rewards.txn;

import static com.travelrewards.rewards.txn.TransitionResult.APPLIED;
import static com.travelrewards.rewards.txn.TransitionResult.DUPLICATE;
import static com.travelrewards.rewards.txn.TransitionResult.ILLEGAL;
import static com.travelrewards.rewards.txn.TransitionResult.OUT_OF_ORDER;

/**
 * The pure transition table (rows = current state, columns = event). No
 * I/O, no clock: given the same inputs it always returns the same answer,
 * which is what lets the whole 6 x 4 matrix be tested exhaustively.
 *
 * <pre>
 *                AUTHORIZED     CLEARED        REVERSED       REFUNDED
 * (no row)       APPLIED        OUT_OF_ORDER   OUT_OF_ORDER   OUT_OF_ORDER
 * AUTHORIZED     DUPLICATE      APPLIED        APPLIED        OUT_OF_ORDER
 * CLEARED        DUPLICATE      DUPLICATE      ILLEGAL        APPLIED
 * REVERSED       DUPLICATE      ILLEGAL        DUPLICATE      ILLEGAL
 * REFUNDED       DUPLICATE      DUPLICATE      ILLEGAL        DUPLICATE
 * DECLINED       ILLEGAL        ILLEGAL        ILLEGAL        ILLEGAL
 * </pre>
 *
 * DUPLICATE also covers stale late arrivals (e.g. AUTHORIZED after CLEARED):
 * the information is already superseded, so acknowledging is the right answer.
 */
public final class TxnTransitions {

    private TxnTransitions() {}

    /** @param next the state after this event; equals the current state (null if no row) unless {@code result} is APPLIED */
    public record Decision(TransitionResult result, TxnStatus next) {}

    /** @param current null means no row exists for this transaction yet */
    public static Decision decide(TxnStatus current, TxnEventType event) {
        if (current == null) {
            return event == TxnEventType.AUTHORIZED
                    ? applied(TxnStatus.AUTHORIZED)
                    : new Decision(OUT_OF_ORDER, null);
        }
        return switch (current) {
            case AUTHORIZED -> switch (event) {
                case AUTHORIZED -> same(DUPLICATE, current);
                case CLEARED -> applied(TxnStatus.CLEARED);
                case REVERSED -> applied(TxnStatus.REVERSED);
                case REFUNDED -> same(OUT_OF_ORDER, current);
            };
            case CLEARED -> switch (event) {
                case AUTHORIZED, CLEARED -> same(DUPLICATE, current);
                case REVERSED -> same(ILLEGAL, current);
                case REFUNDED -> applied(TxnStatus.REFUNDED);
            };
            case REVERSED -> switch (event) {
                case AUTHORIZED, REVERSED -> same(DUPLICATE, current);
                case CLEARED, REFUNDED -> same(ILLEGAL, current);
            };
            case REFUNDED -> switch (event) {
                case AUTHORIZED, CLEARED, REFUNDED -> same(DUPLICATE, current);
                case REVERSED -> same(ILLEGAL, current);
            };
            case DECLINED -> same(ILLEGAL, current);
        };
    }

    private static Decision applied(TxnStatus next) {
        return new Decision(APPLIED, next);
    }

    private static Decision same(TransitionResult result, TxnStatus current) {
        return new Decision(result, current);
    }
}
