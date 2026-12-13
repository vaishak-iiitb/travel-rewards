package com.travelrewards.booking.bookings;

import com.travelrewards.booking.saga.SagaRepository;
import com.travelrewards.booking.saga.SagaState;
import com.travelrewards.booking.saga.SagaTransitions;
import com.travelrewards.commons.error.ConflictException;
import com.travelrewards.commons.error.NotFoundException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * POST /api/bookings/{id}/cancel (S27). One local transaction: lock the booking row, check it can be
 * cancelled, move it CONFIRMED -> CANCELLING and re-open its saga into the first cancellation step,
 * due now. The saga then refunds the payment, refunds the coins and puts the seats back, retrying each
 * until it succeeds, and finally marks the booking CANCELLED.
 *
 * <p>Policy (simulated, deliberately simple): a CONFIRMED booking can be cancelled until its flight
 * departs, for a full refund of cash and coins. Idempotent by state: cancelling a booking that is
 * already CANCELLING or CANCELLED answers with its current state, so no Idempotency-Key is needed.
 */
public class BookingCancellation {

    /** What happened: {@code started} is false when the cancellation was already under way or done. */
    public record Result(UUID sagaId, boolean started) {}

    private final JdbcClient jdbc;
    private final SagaRepository sagas;
    private final Clock clock;
    private final TransactionTemplate tx;

    public BookingCancellation(JdbcClient jdbc, SagaRepository sagas, Clock clock, DataSource dataSource) {
        this.jdbc = jdbc;
        this.sagas = sagas;
        this.clock = clock;
        this.tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    public Result cancel(UUID bookingId, UUID userId) {
        return tx.execute(status -> {
            Instant now = clock.instant();
            record Row(String status, Instant departureAt, UUID sagaId) {}
            Optional<Row> row = jdbc.sql("""
                    SELECT b.status, fi.departure_at, s.id AS saga_id
                    FROM bookings b
                    JOIN fare_buckets fb ON fb.id = b.fare_bucket_id
                    JOIN flight_instances fi ON fi.id = fb.flight_instance_id
                    JOIN saga_instances s ON s.booking_id = b.id
                    WHERE b.id = :id AND b.user_id = :user
                    FOR UPDATE OF b""")
                    .param("id", bookingId).param("user", userId)
                    .query((rs, n) -> new Row(rs.getString("status"), rs.getTimestamp("departure_at").toInstant(),
                            (UUID) rs.getObject("saga_id")))
                    .optional();
            Row b = row.orElseThrow(() -> new NotFoundException("BOOKING_NOT_FOUND", "No booking " + bookingId));
            switch (BookingStatus.valueOf(b.status())) {
                case CANCELLING, CANCELLED -> {
                    return new Result(b.sagaId(), false);
                }
                case CONFIRMED -> { }
                default -> throw new ConflictException("BOOKING_NOT_CANCELLABLE",
                        "Booking " + bookingId + " is " + b.status() + "; only a CONFIRMED booking can be cancelled");
            }
            if (!now.isBefore(b.departureAt())) {
                throw new ConflictException("BOOKING_DEPARTED", "The flight of booking " + bookingId + " has departed");
            }
            jdbc.sql("UPDATE bookings SET status = 'CANCELLING', updated_at = :now WHERE id = :id")
                    .param("id", bookingId).param("now", Timestamp.from(now)).update();
            SagaState first = SagaTransitions.cancel(SagaState.CONFIRMED);
            if (!sagas.reopenForCancellation(bookingId, first, now)) {
                throw new IllegalStateException("booking " + bookingId + " is CONFIRMED but its saga is not");
            }
            return new Result(b.sagaId(), true);
        });
    }
}
