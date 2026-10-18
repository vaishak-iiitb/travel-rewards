package com.travelrewards.rewards.txn;

import com.travelrewards.rewards.rules.EarnDecision;
import com.travelrewards.rewards.wallet.ClawbackResult;

/**
 * What {@link CardTransactionEventHandler#handle} did. {@code earn} is set
 * only for an applied CLEARED event; {@code clawback} only for an applied
 * REFUNDED event that had coins to take back (null when none had been earned).
 */
public record HandlingOutcome(TransitionResult result, EarnDecision earn, ClawbackResult clawback) {

    public static HandlingOutcome of(TransitionResult result) {
        return new HandlingOutcome(result, null, null);
    }
}
