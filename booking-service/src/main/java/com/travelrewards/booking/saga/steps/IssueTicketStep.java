package com.travelrewards.booking.saga.steps;

import com.travelrewards.booking.inventory.Hold;
import com.travelrewards.booking.inventory.HoldService;
import com.travelrewards.booking.saga.BookingStep;
import com.travelrewards.booking.saga.SagaContext;
import com.travelrewards.booking.saga.SagaStep;
import com.travelrewards.booking.saga.StepResult;
import com.travelrewards.commons.id.Ids;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * S5, the pivot (ADR-15): in ONE local transaction, confirm the hold (only if still ACTIVE and inside
 * its TTL, ADR-18's "expiry vs confirm is one atomic decision"), give the booking a PNR and issue one
 * ticket per passenger. After this commits the customer has a ticket and the saga only goes forward.
 * If the hold is gone, nothing is written and the step fails: payment and coins are compensated.
 *
 * <p>Idempotent: the booking row is locked first, and a booking that already has a PNR is already
 * ticketed (PNR and tickets commit together), so a re-run returns the same PNR.
 */
public class IssueTicketStep implements SagaStep {

    static final int PNR_ATTEMPTS = 10;

    private final JdbcClient jdbc;
    private final HoldService holds;
    private final Supplier<String> pnrs;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final TransactionTemplate savepoint;

    public IssueTicketStep(JdbcClient jdbc, HoldService holds, Supplier<String> pnrs, Clock clock, DataSource dataSource) {
        this.jdbc = jdbc;
        this.holds = holds;
        this.pnrs = pnrs;
        this.clock = clock;
        DataSourceTransactionManager tm = new DataSourceTransactionManager(dataSource);
        this.tx = new TransactionTemplate(tm);
        this.savepoint = new TransactionTemplate(tm);
        this.savepoint.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
    }

    @Override
    public BookingStep id() {
        return BookingStep.ISSUE_TICKET;
    }

    @Override
    public StepResult execute(SagaContext ctx) {
        return tx.execute(status -> {
            UUID bookingId = ctx.bookingId();
            Optional<String> existing = jdbc.sql("SELECT pnr FROM bookings WHERE id = :id FOR UPDATE")
                    .param("id", bookingId).query((rs, n) -> Optional.ofNullable(rs.getString("pnr"))).single();
            if (existing.isPresent()) {
                return StepResult.done(Map.of("pnr", existing.get()));
            }
            UUID holdId = ctx.getUuid("hold_id");
            if (!holds.confirm(holdId)) { // joins this transaction (same DataSource)
                Hold h = holds.get(holdId);
                return new StepResult.Failed(switch (h.status()) {
                    case ACTIVE, EXPIRED -> "HOLD_EXPIRED";
                    default -> "HOLD_" + h.status();
                });
            }
            String pnr = assignPnr(bookingId);
            issueTickets(bookingId, clock.instant());
            return StepResult.done(Map.of("pnr", pnr));
        });
    }

    /** Random PNR under a savepoint: a collision with another booking's PNR rolls back only the attempt. */
    private String assignPnr(UUID bookingId) {
        for (int i = 0; i < PNR_ATTEMPTS; i++) {
            String candidate = pnrs.get();
            try {
                savepoint.executeWithoutResult(s -> jdbc.sql("UPDATE bookings SET pnr = :pnr WHERE id = :id AND pnr IS NULL")
                        .param("pnr", candidate).param("id", bookingId).update());
                return candidate;
            } catch (DuplicateKeyException collision) {
                // taken by another booking: try another code
            }
        }
        throw new IllegalStateException("no free PNR after " + PNR_ATTEMPTS + " attempts"); // -> Retry
    }

    /** One ticket per passenger, in passenger order; ON CONFLICT keeps a re-run from issuing twice. */
    private void issueTickets(UUID bookingId, Instant at) {
        List<UUID> passengers = jdbc.sql("SELECT id FROM passengers WHERE booking_id = :b ORDER BY seq")
                .param("b", bookingId).query(UUID.class).list();
        for (UUID passenger : passengers) {
            jdbc.sql("""
                    INSERT INTO tickets (id, booking_id, passenger_id, ticket_no, issued_at)
                    VALUES (:id, :b, :p, '999' || lpad(nextval('ticket_no_seq')::text, 10, '0'), :at)
                    ON CONFLICT (booking_id, passenger_id) DO NOTHING""")
                    .param("id", Ids.newId(clock)).param("b", bookingId).param("p", passenger)
                    .param("at", Timestamp.from(at)).update();
        }
    }
}
