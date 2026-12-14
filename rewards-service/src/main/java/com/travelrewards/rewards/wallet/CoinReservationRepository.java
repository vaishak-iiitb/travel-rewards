package com.travelrewards.rewards.wallet;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

public class CoinReservationRepository {

    private final JdbcClient jdbcClient;

    public CoinReservationRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    /**
     * Same insert-then-fallback shape used everywhere else in this codebase
     * (IdempotencyService, OutboxRepository, LedgerService, LedgerAccountRepository):
     * {@code UNIQUE(booking_ref)} is the real guarantee, this is just how a
     * caller discovers whether it won the insert.
     *
     * @return the id if this call created the reservation, empty if one already existed for this bookingRef
     */
    public Optional<UUID> tryInsert(UUID id, UUID userId, String bookingRef, long amount, Instant expiresAt) {
        return jdbcClient.sql("""
                INSERT INTO coin_reservations (id, user_id, booking_ref, amount, status, expires_at)
                VALUES (:id, :userId, :bookingRef, :amount, 'RESERVED', :expiresAt)
                ON CONFLICT (booking_ref) DO NOTHING
                RETURNING id
                """)
                .param("id", id)
                .param("userId", userId)
                .param("bookingRef", bookingRef)
                .param("amount", amount)
                .param("expiresAt", Timestamp.from(expiresAt))
                .query((rs, rowNum) -> (UUID) rs.getObject("id"))
                .optional();
    }

    public CoinReservation find(UUID id) {
        return jdbcClient.sql("""
                SELECT id, user_id, booking_ref, amount, status, expires_at
                FROM coin_reservations WHERE id = :id
                """)
                .param("id", id)
                .query(this::mapRow)
                .single();
    }

    public Optional<CoinReservation> findOptional(UUID id) {
        return jdbcClient.sql("""
                SELECT id, user_id, booking_ref, amount, status, expires_at
                FROM coin_reservations WHERE id = :id
                """)
                .param("id", id)
                .query(this::mapRow)
                .optional();
    }

    public CoinReservation findByBookingRef(String bookingRef) {
        return jdbcClient.sql("""
                SELECT id, user_id, booking_ref, amount, status, expires_at
                FROM coin_reservations WHERE booking_ref = :bookingRef
                """)
                .param("bookingRef", bookingRef)
                .query(this::mapRow)
                .single();
    }

    public Optional<CoinReservation> findOptionalByBookingRef(String bookingRef) {
        return jdbcClient.sql("""
                SELECT id, user_id, booking_ref, amount, status, expires_at
                FROM coin_reservations WHERE booking_ref = :bookingRef
                """)
                .param("bookingRef", bookingRef)
                .query(this::mapRow)
                .optional();
    }

    /**
     * Serializes reserve and release-by-booking_ref for one booking_ref until the transaction ends.
     * Taken first, before the wallet lock: the documented order is advisory lock, wallet row, lots.
     */
    public void lockBookingRef(String bookingRef) {
        jdbcClient.sql("SELECT pg_advisory_xact_lock(hashtextextended(:ref, 11))")
                .param("ref", bookingRef).query((rs, n) -> 1).single();
    }

    public boolean isReleasedRef(String bookingRef) {
        return jdbcClient.sql("SELECT EXISTS (SELECT 1 FROM released_booking_refs WHERE booking_ref = :ref)")
                .param("ref", bookingRef).query(Boolean.class).single();
    }

    public void tombstone(String bookingRef, Instant at) {
        jdbcClient.sql("INSERT INTO released_booking_refs (booking_ref, released_at) VALUES (:ref, :at) ON CONFLICT DO NOTHING")
                .param("ref", bookingRef).param("at", Timestamp.from(at)).update();
    }

    /**
     * Conditional status transition: only succeeds if the row is currently
     * in {@code from}. This is the same "WHERE status = expected" guard
     * {@code HoldsStep} will use for inventory holds in S16/S21 - the
     * transition itself is the concurrency control, no extra locking needed
     * (unlike {@link #tryInsert}'s sibling operations on the wallet, which
     * need the wallet row lock because they also read-then-decide an amount).
     *
     * @return true if the transition happened, false if the row wasn't in {@code from} (a no-op the caller must interpret: already-done, or illegal)
     */
    public boolean transitionStatus(UUID id, ReservationStatus from, ReservationStatus to) {
        int rows = jdbcClient.sql("UPDATE coin_reservations SET status = :to WHERE id = :id AND status = :from")
                .param("to", to.name())
                .param("id", id)
                .param("from", from.name())
                .update();
        return rows == 1;
    }

    private CoinReservation mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new CoinReservation(
                (UUID) rs.getObject("id"),
                (UUID) rs.getObject("user_id"),
                rs.getString("booking_ref"),
                rs.getLong("amount"),
                ReservationStatus.valueOf(rs.getString("status")),
                rs.getTimestamp("expires_at").toInstant());
    }
}
