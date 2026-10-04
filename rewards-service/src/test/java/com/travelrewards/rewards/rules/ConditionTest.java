package com.travelrewards.rewards.rules;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

/** Table-driven tests for every {@link Operator}, via {@link Condition#test}. */
class ConditionTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TxnContext CTX = new TxnContext("AIRLINE", 15_000, "4511");

    private static JsonNode json(String text) {
        try {
            return MAPPER.readTree(text);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    void inMatchesWhenCategoryIsInTheList() {
        Condition c = new Condition("category", Operator.IN, json("[\"AIRLINE\",\"HOTEL\"]"));
        assertThat(c.test(CTX)).isTrue();
    }

    @Test
    void inDoesNotMatchWhenCategoryIsAbsent() {
        Condition c = new Condition("category", Operator.IN, json("[\"HOTEL\",\"CAR_RENTAL\"]"));
        assertThat(c.test(CTX)).isFalse();
    }

    @Test
    void eqMatchesExactText() {
        Condition c = new Condition("mcc", Operator.EQ, json("\"4511\""));
        assertThat(c.test(CTX)).isTrue();
    }

    @Test
    void eqDoesNotMatchDifferentText() {
        Condition c = new Condition("mcc", Operator.EQ, json("\"9999\""));
        assertThat(c.test(CTX)).isFalse();
    }

    @Test
    void gteBoundaryIsInclusive() {
        assertThat(new Condition("amount_paise", Operator.GTE, json("15000")).test(CTX)).isTrue();  // equal
        assertThat(new Condition("amount_paise", Operator.GTE, json("15001")).test(CTX)).isFalse(); // one over
        assertThat(new Condition("amount_paise", Operator.GTE, json("14999")).test(CTX)).isTrue();  // one under
    }

    @Test
    void lteBoundaryIsInclusive() {
        assertThat(new Condition("amount_paise", Operator.LTE, json("15000")).test(CTX)).isTrue();  // equal
        assertThat(new Condition("amount_paise", Operator.LTE, json("14999")).test(CTX)).isFalse(); // one under
        assertThat(new Condition("amount_paise", Operator.LTE, json("15001")).test(CTX)).isTrue();  // one over
    }

    @Test
    void betweenIsInclusiveOnBothEnds() {
        assertThat(new Condition("amount_paise", Operator.BETWEEN, json("[15000,20000]")).test(CTX)).isTrue();  // at min
        assertThat(new Condition("amount_paise", Operator.BETWEEN, json("[10000,15000]")).test(CTX)).isTrue();  // at max
        assertThat(new Condition("amount_paise", Operator.BETWEEN, json("[15001,20000]")).test(CTX)).isFalse(); // just below range
        assertThat(new Condition("amount_paise", Operator.BETWEEN, json("[1,14999]")).test(CTX)).isFalse();     // just above range
    }

    @Test
    void unknownFieldThrows() {
        Condition c = new Condition("not_a_real_field", Operator.EQ, json("\"x\""));
        assertThatThrownBy(() -> c.test(CTX)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void numericOperatorOnTextFieldThrows() {
        Condition c = new Condition("category", Operator.GTE, json("100"));
        assertThatThrownBy(() -> c.test(CTX)).isInstanceOf(IllegalArgumentException.class);
    }
}
