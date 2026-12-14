package com.travelrewards.rewards.jobs;

import com.travelrewards.rewards.wallet.ReservationService;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Reservation TTL sweeper (FR-R7). Finds RESERVED reservations past
 * {@code expires_at} and expires each one in its own transaction through
 * {@link ReservationService#expire}, which restores the exact lots under the
 * wallet lock. If the saga commits or releases the same reservation at the
 * same moment, exactly one of them wins (the status transition is guarded and
 * happens under the wallet lock), and the loser is a no-op.
 *
 * <p>The candidate query takes no locks. A row picked by two sweepers is
 * expired once: the second one's guarded transition matches 0 rows.
 */
public class ReservationSweeper {

    private final JdbcClient jdbc;
    private final ReservationService reservations;
    private final Clock clock;

    public ReservationSweeper(JdbcClient jdbc, ReservationService reservations, Clock clock) {
        this.jdbc = jdbc;
        this.reservations = reservations;
        this.clock = clock;
    }

    /** @return reservations expired by this call */
    public int sweep(int limit) {
        List<UUID> due = jdbc.sql("""
                SELECT id FROM coin_reservations
                WHERE status = 'RESERVED' AND expires_at <= :now
                ORDER BY expires_at
                LIMIT :limit
                """)
                .param("now", Timestamp.from(clock.instant())).param("limit", limit)
                .query((rs, n) -> (UUID) rs.getObject(1)).list();
        int expired = 0;
        for (UUID id : due) {
            if (reservations.expire(id)) {
                expired++;
            }
        }
        return expired;
    }
}
