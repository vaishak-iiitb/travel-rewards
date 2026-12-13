package com.travelrewards.payment.domain;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

public class PaymentRepository {

    private static final String COLUMNS = """
            id, merchant_ref, amount_paise, currency, card_token, status, decline_code,
            authorized_at, auth_expires_at, captured_at, voided_at, refunded_at""";

    private final JdbcClient jdbc;

    public PaymentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Serializes everything that concerns one merchant_ref (authorize vs void-by-reference)
     * for the rest of the transaction. Different refs never wait on each other.
     */
    public void lockReference(String merchantRef) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:ref, 7))").param("ref", merchantRef)
                .query((rs, n) -> 1).single();
    }

    public boolean isReferenceVoided(String merchantRef) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM voided_references WHERE merchant_ref = :ref)")
                .param("ref", merchantRef).query(Boolean.class).single();
    }

    public void tombstoneReference(String merchantRef, Instant at) {
        jdbc.sql("INSERT INTO voided_references (merchant_ref, voided_at) VALUES (:ref, :at) ON CONFLICT DO NOTHING")
                .param("ref", merchantRef).param("at", Timestamp.from(at)).update();
    }

    public void insert(Payment p, Instant createdAt) {
        jdbc.sql("""
                INSERT INTO payments (id, merchant_ref, amount_paise, currency, card_token, status, decline_code,
                                      authorized_at, auth_expires_at, created_at)
                VALUES (:id, :ref, :amount, :currency, :token, :status, :decline, :authAt, :expiresAt, :createdAt)
                """)
                .param("id", p.id()).param("ref", p.merchantRef()).param("amount", p.amountPaise())
                .param("currency", p.currency()).param("token", p.cardToken()).param("status", p.status().name())
                .param("decline", p.declineCode()).param("authAt", ts(p.authorizedAt()))
                .param("expiresAt", ts(p.authExpiresAt())).param("createdAt", Timestamp.from(createdAt))
                .update();
    }

    public Optional<Payment> find(UUID id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM payments WHERE id = :id").param("id", id).query(this::map).optional();
    }

    public Optional<Payment> findForUpdate(UUID id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM payments WHERE id = :id FOR UPDATE").param("id", id)
                .query(this::map).optional();
    }

    public Optional<Payment> findByReference(String merchantRef) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM payments WHERE merchant_ref = :ref").param("ref", merchantRef)
                .query(this::map).optional();
    }

    /** Authorizations nobody captured or voided before they lapsed (funds no longer held): for reconciliation. */
    public int countExpiredAuthorizations(Instant now) {
        return jdbc.sql("SELECT COUNT(*)::int FROM payments WHERE status = 'AUTHORIZED' AND auth_expires_at < :now")
                .param("now", java.sql.Timestamp.from(now)).query(Integer.class).single();
    }

    public Optional<Payment> findByReferenceForUpdate(String merchantRef) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM payments WHERE merchant_ref = :ref FOR UPDATE")
                .param("ref", merchantRef).query(this::map).optional();
    }

    /** Guarded transition: only from the status the caller read under its row lock. */
    public void transition(UUID id, PaymentStatus from, PaymentStatus to, Instant at) {
        String column = switch (to) {
            case CAPTURED -> "captured_at";
            case VOIDED -> "voided_at";
            case REFUNDED -> "refunded_at";
            default -> throw new IllegalArgumentException("not a transition target: " + to);
        };
        int updated = jdbc.sql("UPDATE payments SET status = :to, " + column + " = :at, version = version + 1 "
                        + "WHERE id = :id AND status = :from")
                .param("to", to.name()).param("at", Timestamp.from(at)).param("id", id).param("from", from.name())
                .update();
        if (updated != 1) {
            throw new IllegalStateException("payment " + id + " was not " + from + " under its row lock");
        }
    }

    private Payment map(ResultSet rs, int n) throws SQLException {
        return new Payment((UUID) rs.getObject("id"), rs.getString("merchant_ref"), rs.getLong("amount_paise"),
                rs.getString("currency"), rs.getString("card_token"), PaymentStatus.valueOf(rs.getString("status")),
                rs.getString("decline_code"), instant(rs, "authorized_at"), instant(rs, "auth_expires_at"),
                instant(rs, "captured_at"), instant(rs, "voided_at"), instant(rs, "refunded_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp ts = rs.getTimestamp(column);
        return ts == null ? null : ts.toInstant();
    }

    private static Timestamp ts(Instant i) {
        return i == null ? null : Timestamp.from(i);
    }
}
