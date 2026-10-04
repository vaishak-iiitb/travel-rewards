package com.travelrewards.rewards.rules;

import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Atomic, race-free cap enforcement against {@code reward_cap_usage}
 * (ADR-09: "atomic UPDATE ... SET used = used + :n WHERE used + :n <= :max,
 * partial grant if near cap"). {@link #tryConsume} grants
 * {@code min(requested, max - alreadyUsed)}, clamped to zero, in a single
 * SQL statement - no read-then-write race window exists because the whole
 * computation (how much room is left, how much to actually add) happens
 * inside one Postgres statement under a row lock, not in two round-trips
 * from Java.
 *
 * <p>The CTE's {@code FOR UPDATE} is what makes this safe under concurrency:
 * two simultaneous callers requesting room in the same (user, rule, period)
 * bucket are serialized by the row lock, so the second one always computes
 * its grant against the first one's already-applied usage, never a stale
 * read. {@code concurrentCapConsumptionNeverExceedsMax} (the test) proves
 * this the same way S5/S6 proved the wallet lock works: many threads racing
 * a small cap, total granted never exceeds it.
 */
public class RewardCapUsageRepository {

    private final JdbcClient jdbcClient;

    public RewardCapUsageRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    /** @return the amount actually granted - may be less than {@code requested} (partial grant) or zero (cap already exhausted). Never negative, never pushes {@code used} past {@code maxCoins}. */
    public long tryConsume(UUID userId, String ruleId, String periodKey, long requested, long maxCoins) {
        if (requested <= 0) {
            return 0;
        }

        jdbcClient.sql("""
                INSERT INTO reward_cap_usage (user_id, rule_id, period_key, used)
                VALUES (:userId, :ruleId, :periodKey, 0)
                ON CONFLICT (user_id, rule_id, period_key) DO NOTHING
                """)
                .param("userId", userId)
                .param("ruleId", ruleId)
                .param("periodKey", periodKey)
                .update();

        Long granted = jdbcClient.sql("""
                WITH before AS (
                    SELECT used FROM reward_cap_usage
                    WHERE user_id = :userId AND rule_id = :ruleId AND period_key = :periodKey
                    FOR UPDATE
                )
                UPDATE reward_cap_usage
                SET used = reward_cap_usage.used + LEAST(:requested, GREATEST(:maxCoins - before.used, 0))
                FROM before
                WHERE reward_cap_usage.user_id = :userId
                  AND reward_cap_usage.rule_id = :ruleId
                  AND reward_cap_usage.period_key = :periodKey
                RETURNING LEAST(:requested, GREATEST(:maxCoins - before.used, 0))
                """)
                .param("userId", userId)
                .param("ruleId", ruleId)
                .param("periodKey", periodKey)
                .param("requested", requested)
                .param("maxCoins", maxCoins)
                .query(Long.class)
                .single();

        return granted == null ? 0 : granted;
    }

    public long usedSoFar(UUID userId, String ruleId, String periodKey) {
        Long used = jdbcClient.sql("""
                SELECT used FROM reward_cap_usage WHERE user_id = :userId AND rule_id = :ruleId AND period_key = :periodKey
                """)
                .param("userId", userId)
                .param("ruleId", ruleId)
                .param("periodKey", periodKey)
                .query(Long.class)
                .optional()
                .orElse(0L);
        return used;
    }
}
