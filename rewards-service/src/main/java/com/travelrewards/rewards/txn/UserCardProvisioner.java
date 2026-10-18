package com.travelrewards.rewards.txn;

import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * SIMULATION-ONLY affordance. The spend simulator invents random user and
 * card ids, but {@code card_transactions} has foreign keys to {@code users}
 * and {@code cards}. Rather than drop those keys (rejected: it would weaken
 * the schema for the sake of a test tool), the first event for an unknown
 * user/card lazily creates a placeholder row that cannot log in
 * ({@code password_hash} is not a valid hash). A real card issuer feed would
 * only ever reference users/cards that already exist; S12's registration
 * flow will own real user creation.
 */
public class UserCardProvisioner {

    private final JdbcClient jdbcClient;

    public UserCardProvisioner(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    /** Idempotent: safe to call for users/cards that already exist (real or provisioned). */
    public void ensureExists(UUID userId, UUID cardId) {
        jdbcClient.sql("""
                INSERT INTO users (id, email, password_hash, status)
                VALUES (:id, :email, '!PROVISIONED-NO-LOGIN', 'ACTIVE')
                ON CONFLICT DO NOTHING
                """)
                .param("id", userId)
                .param("email", "provisioned+" + userId + "@travelrewards.invalid")
                .update();

        jdbcClient.sql("""
                INSERT INTO cards (id, user_id, last4, network, status)
                VALUES (:id, :userId, :last4, 'SIMULATED', 'ACTIVE')
                ON CONFLICT DO NOTHING
                """)
                .param("id", cardId)
                .param("userId", userId)
                .param("last4", cardId.toString().substring(0, 4))
                .update();
    }
}
