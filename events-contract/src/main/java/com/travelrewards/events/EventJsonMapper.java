package com.travelrewards.events;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

/**
 * Shared, pre-configured {@link ObjectMapper} for every event envelope and
 * payload in this project. Snake-case naming matches the envelope shape in
 * ADR-11's example ({@code event_id}, {@code occurred_at}, ...) without
 * per-field {@code @JsonProperty} annotations. {@code FAIL_ON_UNKNOWN_PROPERTIES}
 * is off and nulls are omitted on write - both are the compatibility rules
 * from ADR-11 ("add fields only, optional; consumers ignore unknown
 * fields") applied directly to how this mapper behaves.
 */
public final class EventJsonMapper {

    public static final ObjectMapper INSTANCE = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .setSerializationInclusion(JsonInclude.Include.NON_NULL)
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .configure(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS, false);

    private EventJsonMapper() {}
}
