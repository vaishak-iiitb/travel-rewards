package com.travelrewards.rewards.rules;

import java.util.EnumMap;
import java.util.Map;

/**
 * Registry of {@link ConditionEvaluator} strategies, one per {@link Operator}
 * (ADR-09's Strategy pattern). Scope deliberately matches the blueprint's own
 * rule examples: {@code IN}/{@code EQ} compare as text (category, mcc -
 * string fields), {@code GTE}/{@code LTE}/{@code BETWEEN} compare as numbers
 * (amount_paise - the one numeric field). A fully generic type-aware
 * comparator would be more flexible but isn't needed by anything this
 * project's rules actually express; documented here rather than built.
 */
final class ConditionEvaluators {

    private static final Map<Operator, ConditionEvaluator> REGISTRY = new EnumMap<>(Operator.class);

    static {
        REGISTRY.put(Operator.IN, (fieldValue, conditionValue) -> {
            String text = String.valueOf(fieldValue);
            for (var element : conditionValue) {
                if (element.asText().equals(text)) {
                    return true;
                }
            }
            return false;
        });

        REGISTRY.put(Operator.EQ, (fieldValue, conditionValue) -> String.valueOf(fieldValue).equals(conditionValue.asText()));

        REGISTRY.put(Operator.GTE, (fieldValue, conditionValue) -> asLong(fieldValue) >= conditionValue.asLong());

        REGISTRY.put(Operator.LTE, (fieldValue, conditionValue) -> asLong(fieldValue) <= conditionValue.asLong());

        REGISTRY.put(Operator.BETWEEN, (fieldValue, conditionValue) -> {
            long value = asLong(fieldValue);
            long min = conditionValue.get(0).asLong();
            long max = conditionValue.get(1).asLong();
            return value >= min && value <= max; // inclusive both ends
        });
    }

    private ConditionEvaluators() {}

    static ConditionEvaluator forOperator(Operator op) {
        return REGISTRY.get(op);
    }

    private static long asLong(Object fieldValue) {
        if (fieldValue instanceof Long l) {
            return l;
        }
        if (fieldValue instanceof Number n) {
            return n.longValue();
        }
        throw new IllegalArgumentException("Numeric operator used on non-numeric field value: " + fieldValue);
    }
}
