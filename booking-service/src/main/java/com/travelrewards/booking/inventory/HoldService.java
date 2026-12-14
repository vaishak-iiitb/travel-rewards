package com.travelrewards.booking.inventory;

import com.travelrewards.commons.error.ConflictException;
import com.travelrewards.commons.error.NotFoundException;
import com.travelrewards.commons.id.Ids;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Seat holds (ADR-18). Every operation that moves seats changes the hold and the bucket counter in
 * one transaction, so invariant 1 holds at every commit:
 * {@code seats_available + sum(ACTIVE qty) + sum(CONFIRMED qty) = seats_total}.
 * Lock order everywhere: hold row, then bucket row.
 */
public class HoldService {

    private final HoldRepository holds;
    private final FareBucketRepository buckets;
    private final Clock clock;
    private final Duration ttl;
    private final Duration hardCap;
    private final TransactionTemplate tx;

    public HoldService(HoldRepository holds, FareBucketRepository buckets, Clock clock, Duration ttl, Duration hardCap,
                       DataSource dataSource) {
        if (hardCap.compareTo(ttl) < 0) {
            throw new IllegalArgumentException("hold hard cap must be >= ttl");
        }
        this.holds = holds;
        this.buckets = buckets;
        this.clock = clock;
        this.ttl = ttl;
        this.hardCap = hardCap;
        this.tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    /**
     * Holds {@code quantity} seats for a booking. Idempotent per booking: a retry returns the
     * existing hold whatever its state (the saga decides what a non-ACTIVE hold means). The hold row
     * is inserted first: a concurrent retry for the same booking blocks on UNIQUE(booking_id) until
     * this transaction ends, then finds this hold. If the bucket is sold out, the insert rolls back.
     */
    public Hold create(UUID bookingId, UUID fareBucketId, int quantity) {
        if (quantity < 1) {
            throw new IllegalArgumentException("quantity must be >= 1");
        }
        return tx.execute(status -> {
            Instant now = clock.instant();
            Hold fresh = new Hold(Ids.newId(clock), fareBucketId, bookingId, quantity, HoldStatus.ACTIVE,
                    now.plus(ttl), now.plus(hardCap));
            if (!holds.tryInsert(fresh)) {
                Hold existing = holds.findByBooking(bookingId).orElseThrow();
                if (!existing.fareBucketId().equals(fareBucketId) || existing.quantity() != quantity) {
                    throw new ConflictException("HOLD_CONFLICT",
                            "Booking " + bookingId + " already holds " + existing.quantity() + " seats in another bucket or quantity");
                }
                return existing;
            }
            if (buckets.tryReserve(fareBucketId, quantity).isEmpty()) {
                throw new ConflictException("SOLD_OUT", "Fewer than " + quantity + " seats left in fare bucket " + fareBucketId);
            }
            return fresh;
        });
    }

    /**
     * ACTIVE -> CONFIRMED, only while the hold is still inside its expires_at. False means the hold
     * is gone (swept, released, past its TTL) and the saga must compensate. Expiry and confirm are
     * therefore one atomic decision in the database, not a race against the sweeper's schedule.
     */
    public boolean confirm(UUID holdId) {
        return Boolean.TRUE.equals(tx.execute(status -> holds.confirm(holdId, clock.instant())));
    }

    /** ACTIVE -> RELEASED and seats back, atomically. False (no-op) if the hold was not ACTIVE. */
    public boolean release(UUID holdId) {
        return Boolean.TRUE.equals(tx.execute(status -> endAndRestore(holdId, HoldStatus.RELEASED)));
    }

    /**
     * A confirmed booking was cancelled (S27): CONFIRMED -> CANCELLED and its seats back, atomically.
     * False (no-op) if the booking has no CONFIRMED hold, e.g. a re-run after it already happened.
     */
    public boolean cancelConfirmed(UUID bookingId) {
        return Boolean.TRUE.equals(tx.execute(status -> holds.findByBooking(bookingId)
                .flatMap(h -> holds.cancelConfirmed(h.id()))
                .map(h -> {
                    buckets.restore(h.fareBucketId(), h.quantity());
                    return true;
                })
                .orElse(false)));
    }

    /** Extends a live hold by up to {@code by}, never past its hard cap. Empty if it is no longer live. */
    public Optional<Instant> extend(UUID holdId, Duration by) {
        Instant now = clock.instant();
        return tx.execute(status -> holds.extend(holdId, now.plus(by), now));
    }

    /** The sweeper's batch (S17): claim due holds with SKIP LOCKED, mark EXPIRED, restore seats. */
    public List<Hold> expireDue(int limit) {
        return tx.execute(status -> {
            List<Hold> expired = holds.expireDue(clock.instant(), limit);
            for (Hold h : expired) {
                buckets.restore(h.fareBucketId(), h.quantity());
            }
            return expired;
        });
    }

    /** The booking's hold, whatever its state (compensation may not know the hold id). */
    public Optional<Hold> findByBooking(UUID bookingId) {
        return holds.findByBooking(bookingId);
    }

    public Hold get(UUID holdId) {
        return holds.find(holdId).orElseThrow(() -> NotFoundException.of("hold", holdId));
    }

    private boolean endAndRestore(UUID holdId, HoldStatus target) {
        Optional<Hold> ended = holds.endActive(holdId, target);
        ended.ifPresent(h -> buckets.restore(h.fareBucketId(), h.quantity()));
        return ended.isPresent();
    }
}
