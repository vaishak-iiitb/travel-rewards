package com.travelrewards.booking.flights;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/** One indexed query per (route, day, cabin): idx_flights_search, then the fare_buckets unique key. */
public class FlightSearchRepository {

    /** One fare bucket of one flight. The cache stores lists of these. */
    public record FareRow(UUID flightInstanceId, String flightNo, String origin, String destination,
                          Instant departureAt, Instant arrivalAt, UUID fareBucketId, String fareClass,
                          long pricePaise, int seatsAvailable) {}

    static final String SQL = """
            SELECT fi.id AS flight_id, fi.flight_no, fi.origin, fi.destination, fi.departure_at, fi.arrival_at,
                   fb.id AS bucket_id, fb.fare_class, fb.price_paise, fb.seats_available
            FROM flight_instances fi
            JOIN fare_buckets fb ON fb.flight_instance_id = fi.id AND fb.cabin = :cabin
            WHERE fi.origin = :origin AND fi.destination = :destination
              AND fi.departure_at >= :from AND fi.departure_at < :to
              AND fi.status = 'SCHEDULED'
            ORDER BY fi.departure_at, fb.price_paise""";

    private final JdbcClient jdbc;

    public FlightSearchRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public List<FareRow> find(String origin, String destination, Instant from, Instant to, String cabin) {
        return jdbc.sql(SQL)
                .param("origin", origin).param("destination", destination)
                .param("from", Timestamp.from(from)).param("to", Timestamp.from(to)).param("cabin", cabin)
                .query((rs, n) -> new FareRow((UUID) rs.getObject("flight_id"), rs.getString("flight_no"),
                        rs.getString("origin"), rs.getString("destination"), rs.getTimestamp("departure_at").toInstant(),
                        rs.getTimestamp("arrival_at").toInstant(), (UUID) rs.getObject("bucket_id"),
                        rs.getString("fare_class"), rs.getLong("price_paise"), rs.getInt("seats_available")))
                .list();
    }
}
