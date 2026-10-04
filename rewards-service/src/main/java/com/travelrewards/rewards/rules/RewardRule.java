package com.travelrewards.rewards.rules;

import java.time.Instant;
import java.util.List;

/**
 * One version of one rule (the primary key is {@code (rule_id, version)} -
 * blueprint's versioning lets a rule change over time without losing the
 * history of what applied when). {@code effectiveFrom} is inclusive,
 * {@code effectiveTo} is exclusive (null means "still active, no end"); see
 * docs/notes/rule-engine.md for why that boundary choice, not the reverse.
 */
public record RewardRule(
        String ruleId,
        int version,
        int priority,
        Stacking stacking,
        List<Condition> conditions,
        RewardAction action,
        Cap cap,
        Instant effectiveFrom,
        Instant effectiveTo) {

    public boolean matches(TxnContext ctx, Instant now) {
        if (now.isBefore(effectiveFrom)) {
            return false;
        }
        if (effectiveTo != null && !now.isBefore(effectiveTo)) {
            return false;
        }
        return conditions.stream().allMatch(c -> c.test(ctx));
    }
}
