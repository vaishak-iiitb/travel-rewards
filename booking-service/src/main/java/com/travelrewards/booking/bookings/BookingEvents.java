package com.travelrewards.booking.bookings;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.travelrewards.booking.saga.Saga;
import com.travelrewards.booking.saga.SagaFinishListener;
import com.travelrewards.booking.saga.SagaState;
import com.travelrewards.commons.id.Ids;
import com.travelrewards.commons.outbox.OutboxRecord;
import com.travelrewards.commons.outbox.OutboxRepository;
import com.travelrewards.events.EventEnvelope;
import com.travelrewards.events.EventJsonMapper;
import com.travelrewards.events.booking.BookingCancelledPayload;
import com.travelrewards.events.booking.BookingConfirmedPayload;
import com.travelrewards.events.booking.BookingEventTypes;
import com.travelrewards.events.booking.BookingFailedPayload;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Writes BookingConfirmed / BookingFailed to the outbox in the transaction that finishes the booking
 * (ADR-13), and BookingCancelled in the one that finishes a cancellation (S27). The orchestrator calls
 * this only when that transaction moved the booking out of PENDING (or CANCELLING), so there is one
 * outcome event per booking, plus one cancellation event if it was cancelled. Kafka delivery is still at-least-once (the publisher may resend
 * after a crash): consumers dedupe by event_id, which gives an exactly-once effect, not delivery.
 */
public class BookingEvents implements SagaFinishListener {

    private final JdbcClient jdbc;
    private final OutboxRepository outbox;
    private final Clock clock;

    public BookingEvents(JdbcClient jdbc, OutboxRepository outbox, Clock clock) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.clock = clock;
    }

    @Override
    public void finished(Saga saga, SagaState terminal, Map<String, Object> context, Instant at) {
        UUID bookingId = saga.bookingId();
        Row b = jdbc.sql("""
                SELECT user_id, pnr, fare_bucket_id, passenger_count, total_paise, coins_used, cash_paise, failure_reason
                FROM bookings WHERE id = :id""")
                .param("id", bookingId)
                .query((rs, n) -> new Row(rs.getObject("user_id", UUID.class), rs.getString("pnr"),
                        rs.getObject("fare_bucket_id", UUID.class), rs.getInt("passenger_count"), rs.getLong("total_paise"),
                        rs.getLong("coins_used"), rs.getLong("cash_paise"), rs.getString("failure_reason")))
                .single();
        if (terminal == SagaState.CONFIRMED) {
            append(bookingId, BookingEventTypes.BOOKING_CONFIRMED, saga.id(), at, new BookingConfirmedPayload(bookingId, b.userId,
                    b.pnr, b.fareBucketId, b.passengers, b.totalPaise, b.coinsUsed, b.cashPaise, at));
        } else if (terminal == SagaState.COMPENSATED) {
            append(bookingId, BookingEventTypes.BOOKING_FAILED, saga.id(), at,
                    new BookingFailedPayload(bookingId, b.userId, b.failureReason, at));
        } else if (terminal == SagaState.CANCELLED) {
            append(bookingId, BookingEventTypes.BOOKING_CANCELLED, saga.id(), at,
                    new BookingCancelledPayload(bookingId, b.userId, b.pnr, b.coinsUsed, b.cashPaise, at));
        }
    }

    private void append(UUID bookingId, String type, UUID sagaId, Instant at, Object payload) {
        UUID eventId = Ids.newId(clock);
        EventEnvelope<Object> envelope = new EventEnvelope<>(eventId, type, 1, at, "booking", bookingId.toString(),
                null, sagaId.toString(), "booking-service", payload);
        try {
            outbox.append(new OutboxRecord(eventId, BookingEventTypes.TOPIC, "booking", bookingId.toString(),
                    EventJsonMapper.INSTANCE.writeValueAsString(envelope)));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("cannot serialize " + type, e);
        }
    }

    private record Row(UUID userId, String pnr, UUID fareBucketId, int passengers, long totalPaise, long coinsUsed,
                       long cashPaise, String failureReason) {}
}
