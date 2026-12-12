package com.travelrewards.rewards.auth;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/** refresh_tokens (V004). Callers run inside a transaction; {@link #lockByHash} takes a row lock. */
public class RefreshTokenRepository {

    public record RefreshRow(UUID id, UUID familyId, UUID userId, String status, Instant expiresAt) {}

    private final JdbcClient jdbc;

    public RefreshTokenRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(UUID id, UUID familyId, UUID userId, String tokenHash, Instant issuedAt, Instant expiresAt) {
        jdbc.sql("""
                INSERT INTO refresh_tokens (id, family_id, user_id, token_hash, status, issued_at, expires_at)
                VALUES (:id, :family, :user, :hash, 'ACTIVE', :issued, :expires)
                """)
                .param("id", id).param("family", familyId).param("user", userId).param("hash", tokenHash)
                .param("issued", Timestamp.from(issuedAt)).param("expires", Timestamp.from(expiresAt))
                .update();
    }

    public Optional<RefreshRow> lockByHash(String tokenHash) {
        return jdbc.sql("""
                SELECT id, family_id, user_id, status, expires_at FROM refresh_tokens
                WHERE token_hash = :hash FOR UPDATE
                """)
                .param("hash", tokenHash)
                .query((rs, n) -> new RefreshRow((UUID) rs.getObject("id"), (UUID) rs.getObject("family_id"),
                        (UUID) rs.getObject("user_id"), rs.getString("status"), rs.getTimestamp("expires_at").toInstant()))
                .optional();
    }

    public boolean markRotated(UUID id, Instant at) {
        return jdbc.sql("UPDATE refresh_tokens SET status = 'ROTATED', rotated_at = :at WHERE id = :id AND status = 'ACTIVE'")
                .param("id", id).param("at", Timestamp.from(at)).update() == 1;
    }

    public int revokeFamily(UUID familyId) {
        return jdbc.sql("UPDATE refresh_tokens SET status = 'REVOKED' WHERE family_id = :f AND status <> 'REVOKED'")
                .param("f", familyId).update();
    }
}
