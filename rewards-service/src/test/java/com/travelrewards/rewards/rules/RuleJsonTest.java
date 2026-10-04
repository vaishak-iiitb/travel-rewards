package com.travelrewards.rewards.rules;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.core.type.TypeReference;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Proves the JSON shapes from the blueprint's own rule examples actually deserialize correctly, and that a bad "op" value is rejected at parse time. */
class RuleJsonTest {

    @Test
    void deserializesConditionsArray() throws Exception {
        String json = "[{\"field\":\"category\",\"op\":\"IN\",\"value\":[\"AIRLINE\",\"HOTEL\"]},"
                + "{\"field\":\"amount_paise\",\"op\":\"GTE\",\"value\":10000}]";

        List<Condition> conditions = RuleJsonMapper.INSTANCE.readValue(json, new TypeReference<List<Condition>>() {});

        assertThat(conditions).hasSize(2);
        assertThat(conditions.get(0).field()).isEqualTo("category");
        assertThat(conditions.get(0).op()).isEqualTo(Operator.IN);
        assertThat(conditions.get(1).op()).isEqualTo(Operator.GTE);
    }

    @Test
    void deserializesRateBpsAction() throws Exception {
        RewardAction action = RuleJsonMapper.INSTANCE.readValue("{\"type\":\"RATE_BPS\",\"value\":500}", RewardAction.class);
        assertThat(action).isInstanceOf(RewardAction.RateBps.class);
        assertThat(((RewardAction.RateBps) action).value()).isEqualTo(500);
    }

    @Test
    void deserializesFlatCoinsAction() throws Exception {
        RewardAction action = RuleJsonMapper.INSTANCE.readValue("{\"type\":\"FLAT_COINS\",\"value\":100}", RewardAction.class);
        assertThat(action).isInstanceOf(RewardAction.FlatCoins.class);
        assertThat(((RewardAction.FlatCoins) action).value()).isEqualTo(100);
    }

    @Test
    void deserializesCapWithSnakeCaseMaxCoins() throws Exception {
        Cap cap = RuleJsonMapper.INSTANCE.readValue("{\"period\":\"MONTH\",\"max_coins\":2000}", Cap.class);
        assertThat(cap.period()).isEqualTo("MONTH");
        assertThat(cap.maxCoins()).isEqualTo(2000);
    }

    @Test
    void unknownOperatorIsRejectedAtLoadTime() {
        String json = "[{\"field\":\"category\",\"op\":\"STARTS_WITH\",\"value\":\"AIR\"}]";
        assertThatThrownBy(() -> RuleJsonMapper.INSTANCE.readValue(json, new TypeReference<List<Condition>>() {}))
                .isInstanceOf(Exception.class); // Jackson's InvalidFormatException for an unrecognized enum constant
    }

    @Test
    void unknownActionTypeIsRejectedAtLoadTime() {
        assertThatThrownBy(() -> RuleJsonMapper.INSTANCE.readValue("{\"type\":\"MULTIPLY_BY_MOON_PHASE\",\"value\":1}", RewardAction.class))
                .isInstanceOf(Exception.class);
    }
}
