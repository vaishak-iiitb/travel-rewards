package com.travelrewards.rewards.rules;

/** Matches the {@code CHECK (stacking IN (...))} constraint on {@code reward_rules}. See {@link RuleEngine} for how EXCLUSIVE vs ADDITIVE rules combine. */
public enum Stacking {
    EXCLUSIVE,
    ADDITIVE
}
