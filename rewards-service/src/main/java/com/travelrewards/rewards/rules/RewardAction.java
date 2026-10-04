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

    /** Reuses {@link Money#percentBps}: floors, never over-credits - same rounding policy as everywhere else coins are computed from paise. */
    record RateBps(int value) implements RewardAction {
        @Override
        public long computeCoins(long amountPaise) {
            return Money.of(amountPaise, "INR").percentBps(value);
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
