package com.travelrewards.booking.bookings;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/** bookings, passengers and the initial saga_instances row. Writes join the caller's transaction. */
public class BookingRepository {

    /** What a booking needs to know about the fare it is for. */
    public record Fare(UUID fareBucketId, long pricePaise, int seatsAvailable, String cabin, String fareClass,
                       String flightNo, String origin, String destination, Instant departureAt, Instant arrivalAt) {}

    record NewBooking(UUID id, UUID userId, UUID fareBucketId, int passengerCount, long totalPaise, long coinsUsed,
                      long cashPaise, String idempotencyKey, Instant now) {}

    private static final String VIEW_COLUMNS = """
            b.id, b.status, b.pnr, b.passenger_count, b.total_paise, b.coins_used, b.cash_paise, b.failure_reason,
            b.created_at, b.updated_at, b.fare_bucket_id, fb.cabin, fb.fare_class,
            fi.flight_no, fi.origin, fi.destination, fi.departure_at, fi.arrival_at
            """;

    private final JdbcClient jdbc;

    public BookingRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Fare> findFare(UUID fareBucketId) {
        return jdbc.sql("""
                SELECT fb.id, fb.price_paise, fb.seats_available, fb.cabin, fb.fare_class,
                       fi.flight_no, fi.origin, fi.destination, fi.departure_at, fi.arrival_at
                FROM fare_buckets fb JOIN flight_instances fi ON fi.id = fb.flight_instance_id
                WHERE fb.id = :id""")
                .param("id", fareBucketId)
                .query((rs, n) -> new Fare((UUID) rs.getObject("id"), rs.getLong("price_paise"), rs.getInt("seats_available"),
                        rs.getString("cabin"), rs.getString("fare_class"), rs.getString("flight_no"),
                        rs.getString("origin").trim(), rs.getString("destination").trim(),
                        rs.getTimestamp("departure_at").toInstant(), rs.getTimestamp("arrival_at").toInstant()))
                .optional();
    }

    void insertBooking(NewBooking b) {
        jdbc.sql("""
                INSERT INTO bookings (id, user_id, status, fare_bucket_id, passenger_count, total_paise, coins_used,
                                      cash_paise, idempotency_key, created_at, updated_at)
                VALUES (:id, :user, 'PENDING', :bucket, :pax, :total, :coins, :cash, :key, :now, :now)""")
                .param("id", b.id()).param("user", b.userId()).param("bucket", b.fareBucketId())
                .param("pax", b.passengerCount()).param("total", b.totalPaise()).param("coins", b.coinsUsed())
                .param("cash", b.cashPaise()).param("key", b.idempotencyKey()).param("now", Timestamp.from(b.now()))
                .update();
    }

    void insertPassenger(UUID id, UUID bookingId, int seq, CreateBookingRequest.PassengerInput p) {
        jdbc.sql("""
                INSERT INTO passengers (id, booking_id, seq, first_name, last_name, dob, gender)
                VALUES (:id, :booking, :seq, :first, :last, :dob, :gender)""")
                .param("id", id).param("booking", bookingId).param("seq", seq).param("first", p.firstName().strip())
                .param("last", p.lastName().strip()).param("dob", java.sql.Date.valueOf(p.dob()))
                .param("gender", p.gender()).update();
    }

    void insertSaga(UUID sagaId, UUID bookingId, String state, String contextJson, Instant now) {
        jdbc.sql("""
                INSERT INTO saga_instances (id, booking_id, state, attempt, next_retry_at, version, context, updated_at)
                VALUES (:id, :booking, :state, 0, :now, 0, CAST(:context AS JSONB), :now)""")
                .param("id", sagaId).param("booking", bookingId).param("state", state)
                .param("context", contextJson).param("now", Timestamp.from(now)).update();
    }

    /** Owner-only: another user's booking is indistinguishable from a missing one. */
    public Optional<BookingView> find(UUID bookingId, UUID userId) {
        Optional<BookingView> head = jdbc.sql("SELECT " + VIEW_COLUMNS + """
                , s.state AS saga_state, s.attempt, s.next_retry_at
                FROM bookings b
                JOIN fare_buckets fb ON fb.id = b.fare_bucket_id
                JOIN flight_instances fi ON fi.id = fb.flight_instance_id
                LEFT JOIN saga_instances s ON s.booking_id = b.id
                WHERE b.id = :id AND b.user_id = :user""")
                .param("id", bookingId).param("user", userId)
                .query((rs, n) -> view(rs, List.of(), List.of()))
                .optional();
        return head.map(v -> withDetails(v, passengers(bookingId), timeline(bookingId)));
    }

    List<BookingView.Passenger> passengers(UUID bookingId) {
        return jdbc.sql("SELECT first_name, last_name, dob, gender FROM passengers WHERE booking_id = :b ORDER BY seq")
                .param("b", bookingId)
                .query((rs, n) -> new BookingView.Passenger(rs.getString("first_name"), rs.getString("last_name"),
                        rs.getDate("dob").toLocalDate(), rs.getString("gender")))
                .list();
    }

    List<BookingView.Step> timeline(UUID bookingId) {
        return jdbc.sql("""
                SELECT l.step, l.direction, l.outcome, l.detail, l.at
                FROM saga_step_log l JOIN saga_instances s ON s.id = l.saga_id
                WHERE s.booking_id = :b ORDER BY l.id""")
                .param("b", bookingId)
                .query((rs, n) -> new BookingView.Step(rs.getString("step"), rs.getString("direction"),
                        rs.getString("outcome"), rs.getString("detail"), rs.getTimestamp("at").toInstant()))
                .list();
    }

    /** Keyset page in (created_at DESC, id DESC) order; served by idx_bookings_user. Fetches limit + 1. */
    List<BookingView.Summary> page(UUID userId, BookingCursor.Key after, int limitPlusOne) {
        String keyset = after == null ? "" : " AND (b.created_at, b.id) < (:afterAt, :afterId)";
        var spec = jdbc.sql("""
                SELECT b.id, b.status, b.pnr, b.passenger_count, b.total_paise, b.coins_used, b.cash_paise, b.created_at,
                       fi.flight_no, fi.origin, fi.destination, fi.departure_at
                FROM bookings b
                JOIN fare_buckets fb ON fb.id = b.fare_bucket_id
                JOIN flight_instances fi ON fi.id = fb.flight_instance_id
                WHERE b.user_id = :user""" + keyset + " ORDER BY b.created_at DESC, b.id DESC LIMIT :limit")
                .param("user", userId).param("limit", limitPlusOne);
        if (after != null) {
            spec = spec.param("afterAt", Timestamp.from(after.createdAt())).param("afterId", after.id());
        }
        return spec.query((rs, n) -> new BookingView.Summary((UUID) rs.getObject("id"),
                        BookingStatus.valueOf(rs.getString("status")), rs.getString("pnr"), rs.getString("flight_no"),
                        rs.getString("origin").trim(), rs.getString("destination").trim(),
                        rs.getTimestamp("departure_at").toInstant(), rs.getInt("passenger_count"),
                        rs.getLong("total_paise"), rs.getLong("coins_used"), rs.getLong("cash_paise"),
                        rs.getTimestamp("created_at").toInstant()))
                .list();
    }

    private static BookingView view(ResultSet rs, List<BookingView.Passenger> pax, List<BookingView.Step> steps)
            throws SQLException {
        String sagaState = rs.getString("saga_state");
        BookingView.Saga saga = sagaState == null ? null
                : new BookingView.Saga(sagaState, rs.getInt("attempt"), rs.getTimestamp("next_retry_at").toInstant());
        return new BookingView((UUID) rs.getObject("id"), BookingStatus.valueOf(rs.getString("status")),
                rs.getString("pnr"),
                new BookingView.Flight((UUID) rs.getObject("fare_bucket_id"), rs.getString("flight_no"),
                        rs.getString("origin").trim(), rs.getString("destination").trim(),
                        rs.getTimestamp("departure_at").toInstant(), rs.getTimestamp("arrival_at").toInstant(),
                        rs.getString("cabin"), rs.getString("fare_class")),
                rs.getInt("passenger_count"), pax, rs.getLong("total_paise"), rs.getLong("coins_used"),
                rs.getLong("cash_paise"), rs.getString("failure_reason"), rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant(), saga, steps);
    }

    private static BookingView withDetails(BookingView v, List<BookingView.Passenger> pax, List<BookingView.Step> steps) {
        return new BookingView(v.id(), v.status(), v.pnr(), v.flight(), v.passengerCount(), pax, v.totalPaise(),
                v.coinsUsed(), v.cashPaise(), v.failureReason(), v.createdAt(), v.updatedAt(), v.saga(), steps);
    }
}
