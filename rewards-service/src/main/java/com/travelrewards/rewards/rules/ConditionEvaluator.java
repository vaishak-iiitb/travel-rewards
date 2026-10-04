package com.travelrewards.rewards.rules;

import com.fasterxml.jackson.databind.JsonNode;

/** Strategy interface (ADR-09 names this pattern explicitly): one implementation per {@link Operator}, registered in {@link ConditionEvaluators}. */
public interface ConditionEvaluator {
    boolean test(Object fieldValue, JsonNode conditionValue);
}
