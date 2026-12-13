package com.travelrewards.booking.inventory;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

public class HoldRepository {

    private static final String COLUMNS = "id, fare_bucket_id, booking_id, quantity, status, expires_at, hard_expires_at";

    private final JdbcClient jdbc;

    public HoldRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** One hold per booking: a second insert for the same booking does nothing and returns false. */
    public boolean tryInsert(Hold h) {
        return jdbc.sql("""
                INSERT INTO holds (id, fare_bucket_id, booking_id, quantity, status, expires_at, hard_expires_at)
                VALUES (:id, :bucket, :booking, :qty, 'ACTIVE', :expires, :hard)
                ON CONFLICT (booking_id) DO NOTHING""")
                .param("id", h.id()).param("bucket", h.fareBucketId()).param("booking", h.bookingId())
                .param("qty", h.quantity()).param("expires", Timestamp.from(h.expiresAt()))
                .param("hard", Timestamp.from(h.hardExpiresAt()))
                .update() == 1;
    }

    public Optional<Hold> find(UUID id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM holds WHERE id = :id").param("id", id).query(this::map).optional();
    }

    public Optional<Hold> findByBooking(UUID bookingId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM holds WHERE booking_id = :b").param("b", bookingId).query(this::map).optional();
    }

    /** ACTIVE and not yet past expires_at -> CONFIRMED. False if swept, released, expired or already confirmed. */
    public boolean confirm(UUID id, Instant now) {
        return jdbc.sql("""
                UPDATE holds SET status = 'CONFIRMED'
                WHERE id = :id AND status = 'ACTIVE' AND expires_at > :now""")
                .param("id", id).param("now", Timestamp.from(now)).update() == 1;
    }

    /** CONFIRMED -> CANCELLED (S27), returning the hold so its seats go back in the same transaction. Empty if not CONFIRMED. */
    public Optional<Hold> cancelConfirmed(UUID id) {
        return jdbc.sql("UPDATE holds SET status = 'CANCELLED' WHERE id = :id AND status = 'CONFIRMED' RETURNING " + COLUMNS)
                .param("id", id).query(this::map).optional();
    }

    /**
     * ACTIVE -> {@code target} (RELEASED or EXPIRED), returning the hold so the caller can restore
     * its seats in the same transaction. Empty if it was not ACTIVE: someone else already decided.
     */
    public Optional<Hold> endActive(UUID id, HoldStatus target) {
        return jdbc.sql("UPDATE holds SET status = :target WHERE id = :id AND status = 'ACTIVE' RETURNING " + COLUMNS)
                .param("target", target.name()).param("id", id).query(this::map).optional();
    }

    /** Pushes expires_at to min(requested, hard_expires_at) for a live ACTIVE hold. */
    public Optional<Instant> extend(UUID id, Instant requested, Instant now) {
        return jdbc.sql("""
                UPDATE holds SET expires_at = LEAST(:requested, hard_expires_at)
                WHERE id = :id AND status = 'ACTIVE' AND expires_at > :now
                RETURNING expires_at""")
                .param("requested", Timestamp.from(requested)).param("id", id).param("now", Timestamp.from(now))
                .query((rs, n) -> rs.getTimestamp("expires_at").toInstant()).optional();
    }

    /**
     * The sweeper's claim (S17): ACTIVE holds past expires_at, locked with SKIP LOCKED so concurrent
     * sweepers (and a saga confirming one of them) never wait on, or double-process, the same row.
     */
    public List<Hold> expireDue(Instant now, int limit) {
        return jdbc.sql("""
                UPDATE holds SET status = 'EXPIRED'
                WHERE id IN (SELECT id FROM holds WHERE status = 'ACTIVE' AND expires_at <= :now
                             ORDER BY expires_at LIMIT :limit FOR UPDATE SKIP LOCKED)
                  AND status = 'ACTIVE'
                RETURNING""" + " " + COLUMNS)
                .param("now", Timestamp.from(now)).param("limit", limit).query(this::map).list();
    }

    private Hold map(ResultSet rs, int n) throws SQLException {
        return new Hold((UUID) rs.getObject("id"), (UUID) rs.getObject("fare_bucket_id"), (UUID) rs.getObject("booking_id"),
                rs.getInt("quantity"), HoldStatus.valueOf(rs.getString("status")),
                rs.getTimestamp("expires_at").toInstant(), rs.getTimestamp("hard_expires_at").toInstant());
    }
}
