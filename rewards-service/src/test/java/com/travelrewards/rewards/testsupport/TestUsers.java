package com.travelrewards.rewards.testsupport;

import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Test-only helper that inserts a minimal {@code users} row. There is no
 * {@code UserRepository} yet - auth/registration is built in S12 - but
 * {@code coin_wallets.user_id} has a real {@code REFERENCES users(id)}
 * foreign key (see docs/STATE.md), so any test that creates a wallet needs
 * a real user row to satisfy it. Kept deliberately tiny and in test sources
 * only: production user creation will go through S12's real registration
 * flow (password hashing, validation, etc.), never through this shortcut.
 */
public final class TestUsers {

    private TestUsers() {}

    public static UUID insert(JdbcClient jdbcClient) {
        UUID userId = UUID.randomUUID();
        jdbcClient.sql("""
                INSERT INTO users (id, email, password_hash, status)
                VALUES (:id, :email, 'test-hash-not-a-real-password', 'ACTIVE')
                """)
                .param("id", userId)
                .param("email", "user-" + userId + "@test.local")
                .update();
        return userId;
    }
}
