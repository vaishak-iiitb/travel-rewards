package com.travelrewards.rewards.rules;

/**
 * A per-rule, per-period earning cap - e.g. {@code {"period": "MONTH", "max_coins": 2000}}.
 * Enforced against {@code reward_cap_usage} by {@link RewardCapUsageRepository}
 * for every rule that has one, regardless of whether its action is
 * {@link RewardAction.RateBps} or {@link RewardAction.FlatCoins} (a cap is a
 * property of the rule, not of the action shape - see
 * docs/notes/rule-engine.md for the reasoning).
 *
 * <p>Only {@code "MONTH"} is implemented today - {@link RuleEngine} throws
 * on any other period string rather than silently mis-applying an
 * unsupported window. Extend {@code periodKeyFor} when a WEEK/DAY cap is
 * actually needed.
 */
public record Cap(String period, long maxCoins) {}
