package com.travelrewards.rewards.rules;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Loads active rules once at construction and holds them in memory
 * (blueprint: "load active rules (cached, refreshed on change)"). {@link #refresh}
 * re-reads from the repository and atomically swaps the snapshot - readers
 * via {@link #rules} never see a partially-updated list, and never block on
 * a refresh in progress. There is no automatic/scheduled refresh in this
 * session (no admin API exists yet to change a rule and trigger one) -
 * S13+'s rule-admin endpoint is expected to call {@link #refresh} after a
 * write.
 */
public class RuleCache {

    private final RewardRuleRepository repository;
    private final AtomicReference<List<RewardRule>> snapshot = new AtomicReference<>();

    public RuleCache(RewardRuleRepository repository) {
        this.repository = repository;
        refresh();
    }

    public void refresh() {
        snapshot.set(List.copyOf(repository.findActive()));
    }

    public List<RewardRule> rules() {
        return snapshot.get();
    }
}
