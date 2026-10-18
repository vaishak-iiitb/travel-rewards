package com.travelrewards.rewards.rules;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.travelrewards.commons.money.Money;

/**
 * Sealed action type (ADR-09): a rule either pays a rate of the transaction
 * amount, or a flat bonus. The JSON "type" field is the Jackson polymorphic
 * discriminator - {@code {"type": "RATE_BPS", "value": 500}} deserializes to
 * {@code RateBps(500)}. Adding a third action type later (e.g. a multiplier
 * on an already-earned amount) means adding one more record + one more
 * {@code @JsonSubTypes.Type} line; the sealed interface means every
 * {@code switch} on {@code RewardAction} elsewhere in the codebase would
 * fail to compile until updated for the new case - exhaustiveness checking
 * as a safety net for future extension.
 */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
@JsonSubTypes({
        @JsonSubTypes.Type(value = RewardAction.RateBps.class, name = "RATE_BPS"),
        @JsonSubTypes.Type(value = RewardAction.FlatCoins.class, name = "FLAT_COINS")
})
public sealed interface RewardAction permits RewardAction.RateBps, RewardAction.FlatCoins {

    long computeCoins(long amountPaise);

    /**
     * Pays a rate of the transaction amount. {@link Money#percentBps} returns
     * the reward in PAISE (floored, never over-credits); coins are whole
     * rupees (ADR-05: 1 coin = Rs 1 = 100 paise), so the result is floored
     * once more into coins. Rs 100 (10,000 paise) at 500 bps = 500 paise = 5 coins.
     */
    record RateBps(int value) implements RewardAction {

        static final long PAISE_PER_COIN = 100L;

        @Override
        public long computeCoins(long amountPaise) {
            long rewardPaise = Money.of(amountPaise, "INR").percentBps(value);
            return Math.floorDiv(rewardPaise, PAISE_PER_COIN);
        }
    }

    /** A fixed bonus, independent of transaction amount. */
    record FlatCoins(long value) implements RewardAction {
        @Override
        public long computeCoins(long amountPaise) {
            return value;
        }
    }
}
