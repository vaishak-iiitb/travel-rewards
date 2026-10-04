package com.travelrewards.rewards.rules;

/** One rule's contribution to an {@link EarnDecision} - the explainability record the blueprint asks for ("return an EarnDecision that lists which rule produced how many coins"). */
public record RuleContribution(String ruleId, int ruleVersion, long coins) {}
