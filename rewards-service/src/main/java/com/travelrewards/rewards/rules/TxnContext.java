package com.travelrewards.rewards.rules;

/**
 * The fields a {@link Condition} can test against. Deliberately a small,
 * named set of fields (not a generic {@code Map<String,Object>}) so a typo
 * in a condition's "field" value fails loudly via {@link #fieldValue} rather
 * than silently evaluating to null/false.
 */
public record TxnContext(String category, long amountPaise, String mcc) {

    Object fieldValue(String field) {
        return switch (field) {
            case "category" -> category;
            case "amount_paise" -> amountPaise;
            case "mcc" -> mcc;
            default -> throw new IllegalArgumentException("Unknown condition field: " + field);
        };
    }
}
