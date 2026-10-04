package com.travelrewards.rewards.rules;

import java.util.List;

public record EarnDecision(long totalCoins, List<RuleContribution> contributions) {

    public static EarnDecision none() {
        return new EarnDecision(0L, List.of());
    }
}
