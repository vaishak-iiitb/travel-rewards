package com.travelrewards.events.validation;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import org.junit.jupiter.api.Test;

class EventSchemaValidatorTest {

    private static String goodEnvelope() {
        return "{"
                + "\"event_id\":\"" + UUID.randomUUID() + "\","
                + "\"event_type\":\"card.transaction.cleared\","
                + "\"event_version\":1,"
                + "\"occurred_at\":\"2026-10-03T10:15:30.123Z\","
                + "\"aggregate_type\":\"card_transaction\","
                + "\"aggregate_id\":\"txn-1\","
                + "\"producer\":\"spend-simulator\","
                + "\"payload\":{}"
                + "}";
    }

    private static String goodPayload() {
        return "{\"external_txn_id\":\"x\",\"card_id\":\"" + UUID.randomUUID() + "\",\"user_id\":\"" + UUID.randomUUID()
                + "\",\"merchant_name\":\"m\",\"mcc\":\"1234\",\"category\":\"DINING\",\"amount_paise\":100,\"currency\":\"INR\"}";
    }

    @Test
    void goodEnvelopePasses() {
        assertThatCode(() -> EventSchemaValidator.validateEnvelope(goodEnvelope())).doesNotThrowAnyException();
    }

    @Test
    void envelopeMissingRequiredFieldFails() {
        String badJson = "{\"event_type\":\"card.transaction.cleared\",\"event_version\":1,\"occurred_at\":\"2026-10-03T10:15:30.123Z\","
                + "\"aggregate_type\":\"card_transaction\",\"aggregate_id\":\"txn-1\",\"producer\":\"spend-simulator\",\"payload\":{}}"; // missing event_id

        assertThatThrownBy(() -> EventSchemaValidator.validateEnvelope(badJson))
                .isInstanceOf(SchemaValidationException.class)
                .extracting(e -> ((SchemaValidationException) e).violations(), org.assertj.core.api.InstanceOfAssertFactories.list(String.class))
                .anyMatch(v -> v.contains("event_id"));
    }

    @Test
    void envelopeWithBadEventIdFormatFails() {
        String json = "{\"event_id\":\"not-a-uuid\",\"event_type\":\"card.transaction.cleared\",\"event_version\":1,"
                + "\"occurred_at\":\"2026-10-03T10:15:30.123Z\",\"aggregate_type\":\"card_transaction\",\"aggregate_id\":\"txn-1\","
                + "\"producer\":\"spend-simulator\",\"payload\":{}}";

        assertThatThrownBy(() -> EventSchemaValidator.validateEnvelope(json)).isInstanceOf(SchemaValidationException.class);
    }

    @Test
    void envelopeWithNonPositiveEventVersionFails() {
        String json = "{\"event_id\":\"" + UUID.randomUUID() + "\",\"event_type\":\"card.transaction.cleared\",\"event_version\":0,"
                + "\"occurred_at\":\"2026-10-03T10:15:30.123Z\",\"aggregate_type\":\"card_transaction\",\"aggregate_id\":\"txn-1\","
                + "\"producer\":\"spend-simulator\",\"payload\":{}}";

        assertThatThrownBy(() -> EventSchemaValidator.validateEnvelope(json)).isInstanceOf(SchemaValidationException.class);
    }

    @Test
    void malformedJsonFails() {
        assertThatThrownBy(() -> EventSchemaValidator.validateEnvelope("{not valid json"))
                .isInstanceOf(SchemaValidationException.class);
    }

    @Test
    void goodPayloadPasses() {
        assertThatCode(() -> EventSchemaValidator.validateCardTransactionPayload(goodPayload())).doesNotThrowAnyException();
    }

    @Test
    void payloadMissingAmountPaiseFails() {
        String badJson = "{\"external_txn_id\":\"x\",\"card_id\":\"" + UUID.randomUUID() + "\",\"user_id\":\"" + UUID.randomUUID()
                + "\",\"merchant_name\":\"m\",\"mcc\":\"1234\",\"category\":\"DINING\",\"currency\":\"INR\"}"; // missing amount_paise

        assertThatThrownBy(() -> EventSchemaValidator.validateCardTransactionPayload(badJson))
                .isInstanceOf(SchemaValidationException.class);
    }

    @Test
    void payloadWithZeroAmountFails() {
        String badJson = "{\"external_txn_id\":\"x\",\"card_id\":\"" + UUID.randomUUID() + "\",\"user_id\":\"" + UUID.randomUUID()
                + "\",\"merchant_name\":\"m\",\"mcc\":\"1234\",\"category\":\"DINING\",\"amount_paise\":0,\"currency\":\"INR\"}";

        assertThatThrownBy(() -> EventSchemaValidator.validateCardTransactionPayload(badJson))
                .isInstanceOf(SchemaValidationException.class);
    }

    @Test
    void payloadWithInvalidCardIdUuidFails() {
        String badJson = "{\"external_txn_id\":\"x\",\"card_id\":\"not-a-uuid\",\"user_id\":\"" + UUID.randomUUID()
                + "\",\"merchant_name\":\"m\",\"mcc\":\"1234\",\"category\":\"DINING\",\"amount_paise\":100,\"currency\":\"INR\"}";

        assertThatThrownBy(() -> EventSchemaValidator.validateCardTransactionPayload(badJson))
                .isInstanceOf(SchemaValidationException.class);
    }

    @Test
    void extraUnknownFieldsInAnOtherwiseGoodPayloadStillPass() {
        String jsonWithExtra = goodPayload().replaceFirst("\\{", "{\"a_future_field\":\"ignore me\",");
        assertThatCode(() -> EventSchemaValidator.validateCardTransactionPayload(jsonWithExtra)).doesNotThrowAnyException();
    }

}
