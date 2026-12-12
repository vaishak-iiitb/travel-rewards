package com.travelrewards.rewards.auth;

import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/** users table access for authentication (S12). Emails are stored lower-cased. */
public class UserRepository {

    public record UserRow(UUID id, String email, String passwordHash, String status) {}

    private final JdbcClient jdbc;

    public UserRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** @return false if the email is already taken (unique constraint), true if inserted */
    public boolean insert(UUID id, String email, String passwordHash) {
        return jdbc.sql("""
                INSERT INTO users (id, email, password_hash, status) VALUES (:id, :email, :hash, 'ACTIVE')
                ON CONFLICT (email) DO NOTHING
                """)
                .param("id", id).param("email", email).param("hash", passwordHash)
                .update() == 1;
    }

    public Optional<UserRow> findByEmail(String email) {
        return jdbc.sql("SELECT id, email, password_hash, status FROM users WHERE email = :email")
                .param("email", email).query(UserRepository::map).optional();
    }

    public Optional<UserRow> findById(UUID id) {
        return jdbc.sql("SELECT id, email, password_hash, status FROM users WHERE id = :id")
                .param("id", id).query(UserRepository::map).optional();
    }

    private static UserRow map(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new UserRow((UUID) rs.getObject("id"), rs.getString("email"), rs.getString("password_hash"), rs.getString("status"));
    }
}
