package com.travelrewards.rewards.rules;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;

/**
 * One shared, pre-configured {@link ObjectMapper} for reading the
 * {@code conditions}/{@code action}/{@code cap} JSONB columns of
 * {@code reward_rules}. Snake-case naming (so {@code max_coins} in JSON maps
 * to {@code maxCoins} in {@link Cap} without per-field {@code @JsonProperty}
 * annotations) matches the blueprint's JSON examples throughout. Unknown
 * properties are ignored (ADR-11's compatibility rule: consumers tolerate
 * fields they don't know about, so a future field can be added to rule JSON
 * without breaking this reader).
 */
final class RuleJsonMapper {

    static final ObjectMapper INSTANCE = new ObjectMapper()
            .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private RuleJsonMapper() {}
}
