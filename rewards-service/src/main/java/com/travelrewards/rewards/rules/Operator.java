package com.travelrewards.rewards.rules;

/**
 * Matches the operators a {@link Condition} can use. Parsed from the "op"
 * field of each condition's JSON (blueprint 4, ADR-09's rule schema example).
 * Jackson's enum deserialization rejects any string that isn't one of these
 * names, which is what gives us "unknown operator rejected at load" for
 * free - no manual validation needed.
 */
public enum Operator {
    IN,
    EQ,
    GTE,
    LTE,
    BETWEEN
}
