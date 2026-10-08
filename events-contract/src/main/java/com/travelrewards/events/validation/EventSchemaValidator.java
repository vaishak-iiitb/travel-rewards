package com.travelrewards.events.validation;

import com.fasterxml.jackson.databind.JsonNode;
import com.travelrewards.events.EventJsonMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Checks a raw JSON string against the required-field/type rules documented
 * in {@code schemas/envelope.schema.json} and
 * {@code schemas/card-transaction-payload.schema.json}.
 *
 * <p>This is a hand-rolled validator, not a general JSON-Schema engine, by
 * deliberate choice: this project avoids adding a new third-party
 * dependency whose exact Maven coordinates/version can't be verified
 * against what's already proven to resolve (everything else added so far
 * is either in Spring Boot's own managed BOM, or - like Testcontainers
 * modules - follows a pattern already proven to work). The {@code .schema.json}
 * files remain genuinely useful committed documentation and a reference for
 * a real schema-validation library to be swapped in later without changing
 * the wire format; this class enforces the same rules they describe, by
 * hand, for the two things this project's tests actually need: rejecting a
 * structurally bad message, and tolerating one with extra unknown fields.
 */
public final class EventSchemaValidator {

    private EventSchemaValidator() {}

    public static void validateEnvelope(String json) {
        List<String> violations = new ArrayList<>();
        JsonNode node = parse(json, violations);
        if (node == null) {
            throw new SchemaValidationException(violations);
        }

        requireText(node, "event_id", violations);
        requireUuidFormat(node, "event_id", violations);
        requireText(node, "event_type", violations);
        requireMinInt(node, "event_version", 1, violations);
        requireText(node, "occurred_at", violations);
        requireText(node, "aggregate_type", violations);
        requireText(node, "aggregate_id", violations);
        requireText(node, "producer", violations);
        if (!node.has("payload") || !node.get("payload").isObject()) {
            violations.add("'payload' is required and must be an object");
        }

        if (!violations.isEmpty()) {
            throw new SchemaValidationException(violations);
        }
    }

    public static void validateCardTransactionPayload(String json) {
        List<String> violations = new ArrayList<>();
        JsonNode node = parse(json, violations);
        if (node == null) {
            throw new SchemaValidationException(violations);
        }

        requireText(node, "external_txn_id", violations);
        requireText(node, "card_id", violations);
        requireUuidFormat(node, "card_id", violations);
        requireText(node, "user_id", violations);
        requireUuidFormat(node, "user_id", violations);
        requireText(node, "merchant_name", violations);
        requireText(node, "mcc", violations);
        requireText(node, "category", violations);
        requireMinInt(node, "amount_paise", 1, violations);
        requireText(node, "currency", violations);

        if (!violations.isEmpty()) {
            throw new SchemaValidationException(violations);
        }
    }

    private static JsonNode parse(String json, List<String> violations) {
        try {
            return EventJsonMapper.INSTANCE.readTree(json);
        } catch (Exception e) {
            violations.add("not valid JSON: " + e.getMessage());
            return null;
        }
    }

    private static void requireText(JsonNode node, String field, List<String> violations) {
        if (!node.has(field) || !node.get(field).isTextual() || node.get(field).asText().isBlank()) {
            violations.add("'" + field + "' is required and must be a non-blank string");
        }
    }

    private static void requireMinInt(JsonNode node, String field, long min, List<String> violations) {
        if (!node.has(field) || !node.get(field).isIntegralNumber() || node.get(field).asLong() < min) {
            violations.add("'" + field + "' is required and must be an integer >= " + min);
        }
    }

    private static void requireUuidFormat(JsonNode node, String field, List<String> violations) {
        if (!node.has(field) || !node.get(field).isTextual()) {
            return; // requireText already reported the missing/wrong-type case
        }
        try {
            UUID.fromString(node.get(field).asText());
        } catch (IllegalArgumentException e) {
            violations.add("'" + field + "' must be a valid UUID string");
        }
    }
}
