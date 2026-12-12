package com.travelrewards.booking.inventory;

import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Invariant 1 as a query: for every bucket, available + ACTIVE holds + CONFIRMED holds = total, and
 * available is never negative (the CHECK guarantees the latter; this re-asserts it). Report-only:
 * used by tests now and by the e2e invariant checker and reconciliation later.
 */
public class InventoryInvariant {

    public record Violation(UUID fareBucketId, int seatsTotal, int seatsAvailable, int active, int confirmed) {}

    private final JdbcClient jdbc;

    public InventoryInvariant(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public List<Violation> violations() {
        return jdbc.sql("""
                SELECT fb.id, fb.seats_total, fb.seats_available,
                       COALESCE(SUM(h.quantity) FILTER (WHERE h.status = 'ACTIVE'), 0)::int AS active,
                       COALESCE(SUM(h.quantity) FILTER (WHERE h.status = 'CONFIRMED'), 0)::int AS confirmed
                FROM fare_buckets fb
                LEFT JOIN holds h ON h.fare_bucket_id = fb.id AND h.status IN ('ACTIVE', 'CONFIRMED')
                GROUP BY fb.id, fb.seats_total, fb.seats_available
                HAVING fb.seats_available < 0
                    OR fb.seats_available + COALESCE(SUM(h.quantity) FILTER (WHERE h.status IN ('ACTIVE','CONFIRMED')), 0)
                       <> fb.seats_total""")
                .query((rs, n) -> new Violation((UUID) rs.getObject("id"), rs.getInt("seats_total"),
                        rs.getInt("seats_available"), rs.getInt("active"), rs.getInt("confirmed")))
                .list();
    }
}
