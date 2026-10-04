package com.travelrewards.rewards.rules;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Pure unit tests: an in-memory rule list, no database. None of these rules
 * carry a {@link Cap}, so {@code capUsageRepository} is never dereferenced -
 * passing {@code null} for it here is safe and deliberate (cap behavior is
 * covered separately, against real Postgres, in RewardCapUsageRepositoryTest).
 */
class RuleEngineTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-06-15T00:00:00Z"), ZoneOffset.UTC);
    private static final UUID USER = UUID.randomUUID();

    private static JsonNode json(String text) {
        try {
            return MAPPER.readTree(text);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static RewardRule rule(String id, int priority, Stacking stacking, RewardAction action, Instant from, Instant to) {
        return new RewardRule(id, 1, priority, stacking,
                List.of(new Condition("amount_paise", Operator.GTE, json("1"))), // always matches
                action, null, from, to);
    }

    private RuleEngine engineFor(List<RewardRule> rules) {
        return new RuleEngine(() -> rules, null, CLOCK);
    }

    @Test
    void noMatchingRulesYieldsZeroCoinsAndNoContributions() {
        RuleEngine engine = engineFor(List.of());
        var decision = engine.evaluate(new TxnContext("AIRLINE", 10_000, "4511"), USER);
        assertThat(decision.totalCoins()).isZero();
        assertThat(decision.contributions()).isEmpty();
    }

    @Test
    void exclusiveHighestPriorityWinsAloneOtherMatchesIgnored() {
        RewardRule high = rule("high", 100, Stacking.EXCLUSIVE, new RewardAction.FlatCoins(500),
                Instant.parse("2026-01-01T00:00:00Z"), null);
        RewardRule low = rule("low", 10, Stacking.ADDITIVE, new RewardAction.FlatCoins(50),
                Instant.parse("2026-01-01T00:00:00Z"), null);

        var decision = engineFor(List.of(low, high)).evaluate(new TxnContext("AIRLINE", 10_000, "4511"), USER);

        assertThat(decision.totalCoins()).isEqualTo(500); // only "high", not 500+50
        assertThat(decision.contributions()).hasSize(1);
        assertThat(decision.contributions().get(0).ruleId()).isEqualTo("high");
    }

    @Test
    void exclusiveTieAtSamePriorityIsBrokenDeterministicallyByRuleId() {
        RewardRule ruleB = rule("rule-b", 100, Stacking.EXCLUSIVE, new RewardAction.FlatCoins(500),
                Instant.parse("2026-01-01T00:00:00Z"), null);
        RewardRule ruleA = rule("rule-a", 100, Stacking.EXCLUSIVE, new RewardAction.FlatCoins(999),
                Instant.parse("2026-01-01T00:00:00Z"), null);

        var decision = engineFor(List.of(ruleB, ruleA)).evaluate(new TxnContext("AIRLINE", 10_000, "4511"), USER);

        assertThat(decision.contributions()).hasSize(1);
        assertThat(decision.contributions().get(0).ruleId()).isEqualTo("rule-a"); // lower ruleId wins the tie
    }

    @Test
    void additiveRulesAllSumWhenTopPriorityIsAdditive() {
        RewardRule r1 = rule("r1", 100, Stacking.ADDITIVE, new RewardAction.FlatCoins(200),
                Instant.parse("2026-01-01T00:00:00Z"), null);
        RewardRule r2 = rule("r2", 50, Stacking.ADDITIVE, new RewardAction.FlatCoins(30),
                Instant.parse("2026-01-01T00:00:00Z"), null);

        var decision = engineFor(List.of(r1, r2)).evaluate(new TxnContext("AIRLINE", 10_000, "4511"), USER);

        assertThat(decision.totalCoins()).isEqualTo(230);
        assertThat(decision.contributions()).hasSize(2);
    }

    @Test
    void exclusiveRuleBelowTopAdditiveTierDoesNotContribute() {
        RewardRule additiveTop = rule("additive-top", 100, Stacking.ADDITIVE, new RewardAction.FlatCoins(200),
                Instant.parse("2026-01-01T00:00:00Z"), null);
        RewardRule exclusiveLower = rule("exclusive-lower", 50, Stacking.EXCLUSIVE, new RewardAction.FlatCoins(9999),
                Instant.parse("2026-01-01T00:00:00Z"), null);

        var decision = engineFor(List.of(additiveTop, exclusiveLower)).evaluate(new TxnContext("AIRLINE", 10_000, "4511"), USER);

        assertThat(decision.totalCoins()).isEqualTo(200); // exclusiveLower's 9999 never applies
        assertThat(decision.contributions()).hasSize(1);
    }

    @Test
    void effectiveFromIsInclusive() {
        RewardRule r = rule("r", 100, Stacking.EXCLUSIVE, new RewardAction.FlatCoins(1), CLOCK.instant(), null);
        var decision = engineFor(List.of(r)).evaluate(new TxnContext("AIRLINE", 10_000, "4511"), USER);
        assertThat(decision.totalCoins()).isEqualTo(1); // "now" == effectiveFrom still matches
    }

    @Test
    void effectiveFromInTheFutureExcludesTheRule() {
        RewardRule r = rule("r", 100, Stacking.EXCLUSIVE, new RewardAction.FlatCoins(1), CLOCK.instant().plusSeconds(1), null);
        var decision = engineFor(List.of(r)).evaluate(new TxnContext("AIRLINE", 10_000, "4511"), USER);
        assertThat(decision.totalCoins()).isZero();
    }

    @Test
    void effectiveToIsExclusive() {
        RewardRule stillActive = rule("still-active", 100, Stacking.EXCLUSIVE, new RewardAction.FlatCoins(1),
                Instant.parse("2026-01-01T00:00:00Z"), CLOCK.instant().plus(1, ChronoUnit.MILLIS));
        RewardRule justExpired = rule("just-expired", 200, Stacking.EXCLUSIVE, new RewardAction.FlatCoins(999),
                Instant.parse("2026-01-01T00:00:00Z"), CLOCK.instant()); // effectiveTo == now -> excluded

        var decision = engineFor(List.of(stillActive, justExpired)).evaluate(new TxnContext("AIRLINE", 10_000, "4511"), USER);

        assertThat(decision.totalCoins()).isEqualTo(1); // justExpired's 999 never applies
    }
}
