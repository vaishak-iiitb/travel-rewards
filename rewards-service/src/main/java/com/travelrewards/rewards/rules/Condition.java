package com.travelrewards.rewards.rules;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * One line of a rule's "conditions" array - e.g.
 * {@code {"field": "category", "op": "IN", "value": ["AIRLINE", "HOTEL"]}}.
 * All conditions within one {@link RewardRule} are ANDed together (a rule
 * matches only if every one of its conditions passes); rules themselves are
 * effectively ORed by {@link RuleEngine} (any matching rule may contribute).
 */
public record Condition(String field, Operator op, JsonNode value) {

    boolean test(TxnContext ctx) {
        Object fieldValue = ctx.fieldValue(field);
        ConditionEvaluator evaluator = ConditionEvaluators.forOperator(op);
        return evaluator.test(fieldValue, value);
    }
}
