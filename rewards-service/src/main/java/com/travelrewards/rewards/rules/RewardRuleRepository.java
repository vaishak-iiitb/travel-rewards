package com.travelrewards.rewards.rules;

import com.fasterxml.jackson.core.type.TypeReference;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Loads active rules from {@code reward_rules}. Read-only for now: rule
 * authoring (an admin API to insert new rule versions) is out of scope for
 * this session - rules are seeded via a Flyway migration
 * (V003__reward_rules_seed.sql), matching "rules are config, not deploys"
 * (ADR-09) at the infrastructure level even before an admin API exists.
 */
public class RewardRuleRepository {

    private final JdbcClient jdbcClient;

    public RewardRuleRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    public List<RewardRule> findActive() {
        return jdbcClient.sql("""
                SELECT rule_id, version, priority, stacking, conditions, action, cap, effective_from, effective_to
                FROM reward_rules
                WHERE active = true
                """)
                .query(this::mapRow)
                .list();
    }

    private RewardRule mapRow(ResultSet rs, int rowNum) throws SQLException {
        try {
            List<Condition> conditions = RuleJsonMapper.INSTANCE.readValue(
                    rs.getString("conditions"), new TypeReference<List<Condition>>() {});
            RewardAction action = RuleJsonMapper.INSTANCE.readValue(rs.getString("action"), RewardAction.class);
            String capJson = rs.getString("cap");
            Cap cap = capJson == null ? null : RuleJsonMapper.INSTANCE.readValue(capJson, Cap.class);
            var effectiveTo = rs.getTimestamp("effective_to");

            return new RewardRule(
                    rs.getString("rule_id"),
                    rs.getInt("version"),
                    rs.getInt("priority"),
                    Stacking.valueOf(rs.getString("stacking")),
                    conditions,
                    action,
                    cap,
                    rs.getTimestamp("effective_from").toInstant(),
                    effectiveTo == null ? null : effectiveTo.toInstant());
        } catch (Exception e) {
            throw new IllegalStateException("Failed to parse reward_rules row for rule_id=" + rs.getString("rule_id"), e);
        }
    }
}
