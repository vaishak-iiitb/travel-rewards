package com.travelrewards.rewards.rules;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Turns a transaction into an {@link EarnDecision} (ADR-09). Evaluation
 * order: filter to matching rules (effective window + all conditions pass),
 * sort by {@code (priority DESC, ruleId ASC)}, then resolve stacking.
 *
 * <h2>Stacking resolution policy (a real design decision, not obvious from
 * the schema alone - see docs/notes/rule-engine.md for the alternative
 * considered and rejected)</h2>
 * {@code stacking} is a property of each individual rule, not a global
 * setting, so a matching set can contain a mix of EXCLUSIVE and ADDITIVE
 * rules. This engine's policy: look at the single highest-priority matching
 * rule (ties broken by the sort's {@code ruleId ASC} - deterministic, not a
 * configuration error). If that top rule is EXCLUSIVE, it alone contributes
 * - every other matching rule, EXCLUSIVE or ADDITIVE, is ignored, exactly
 * matching "highest priority wins alone". If the top rule is ADDITIVE
 * instead, every matching rule flagged ADDITIVE contributes (summed); any
 * EXCLUSIVE rule present in the matching set but not on top is skipped -
 * its exclusivity only has a say when it IS the top-priority match.
 */
public class RuleEngine {

    private static final DateTimeFormatter MONTH_KEY = DateTimeFormatter.ofPattern("yyyy-MM").withZone(ZoneOffset.UTC);

    private final Supplier<List<RewardRule>> ruleSource;
    private final RewardCapUsageRepository capUsageRepository;
    private final Clock clock;

    public RuleEngine(Supplier<List<RewardRule>> ruleSource, RewardCapUsageRepository capUsageRepository, Clock clock) {
        this.ruleSource = ruleSource;
        this.capUsageRepository = capUsageRepository;
        this.clock = clock;
    }

    public EarnDecision evaluate(TxnContext ctx, UUID userId) {
        Instant now = clock.instant();

        List<RewardRule> matching = ruleSource.get().stream()
                .filter(r -> r.matches(ctx, now))
                .sorted(Comparator.comparing(RewardRule::priority).reversed().thenComparing(RewardRule::ruleId))
                .toList();

        if (matching.isEmpty()) {
            return EarnDecision.none();
        }

        List<RewardRule> toApply;
        if (matching.get(0).stacking() == Stacking.EXCLUSIVE) {
            toApply = List.of(matching.get(0));
        } else {
            toApply = matching.stream().filter(r -> r.stacking() == Stacking.ADDITIVE).toList();
        }

        List<RuleContribution> contributions = new ArrayList<>();
        long total = 0;
        for (RewardRule rule : toApply) {
            long raw = rule.action().computeCoins(ctx.amountPaise());
            long granted = rule.cap() == null ? raw : applyCap(rule, userId, now, raw);
            if (granted > 0) {
                contributions.add(new RuleContribution(rule.ruleId(), rule.version(), granted));
                total += granted;
            }
        }
        return new EarnDecision(total, contributions);
    }

    private long applyCap(RewardRule rule, UUID userId, Instant now, long requested) {
        String periodKey = periodKeyFor(rule.cap().period(), now);
        return capUsageRepository.tryConsume(userId, rule.ruleId(), periodKey, requested, rule.cap().maxCoins());
    }

    private String periodKeyFor(String period, Instant now) {
        if (!"MONTH".equals(period)) {
            throw new IllegalArgumentException("Unsupported cap period: " + period + " (only MONTH is implemented)");
        }
        return MONTH_KEY.format(now);
    }
}
