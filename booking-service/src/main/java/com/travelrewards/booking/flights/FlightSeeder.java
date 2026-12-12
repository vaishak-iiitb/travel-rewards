package com.travelrewards.booking.flights;

import com.travelrewards.commons.id.Ids;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Expands flight_schedules into flight_instances and fare_buckets for a window of days. Idempotent
 * by the natural keys: UNIQUE(schedule_id, departure_at) and UNIQUE(flight_instance_id, cabin,
 * fare_class) with ON CONFLICT DO NOTHING. A rerun creates nothing and, importantly, never resets
 * seats_available on a bucket that already has holds against it.
 */
public class FlightSeeder {

    public record Result(int instancesCreated, int bucketsCreated) {}

    record Schedule(UUID id, String flightNo, String origin, String destination, LocalTime depTime,
                    int durationMin, int daysOfWeek) {
        boolean operatesOn(LocalDate date) {
            int bit = date.getDayOfWeek().getValue() - 1; // Monday = bit 0
            return (daysOfWeek & (1 << bit)) != 0;
        }
    }

    private final JdbcClient jdbc;
    private final JdbcTemplate batch;
    private final Clock clock;
    private final ZoneId zone;
    private final List<FareTemplate> fares;
    private final TransactionTemplate tx;

    public FlightSeeder(JdbcClient jdbc, DataSource dataSource, Clock clock, ZoneId zone, List<FareTemplate> fares) {
        this.jdbc = jdbc;
        this.batch = new JdbcTemplate(dataSource);
        this.clock = clock;
        this.zone = zone;
        this.fares = fares;
        this.tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    /** Seeds [from, from + days). Departure times are the schedule's local time in {@code zone}. */
    public Result seed(LocalDate from, int days) {
        return tx.execute(status -> {
            List<Schedule> schedules = jdbc.sql("""
                    SELECT id, flight_no, origin, destination, dep_time, duration_min, days_of_week
                    FROM flight_schedules ORDER BY flight_no""")
                    .query((rs, n) -> new Schedule((UUID) rs.getObject("id"), rs.getString("flight_no"),
                            rs.getString("origin"), rs.getString("destination"),
                            rs.getObject("dep_time", LocalTime.class), rs.getInt("duration_min"), rs.getInt("days_of_week")))
                    .list();

            List<Object[]> instances = new ArrayList<>();
            List<Object[]> buckets = new ArrayList<>();
            for (Schedule s : schedules) {
                for (int d = 0; d < days; d++) {
                    LocalDate date = from.plusDays(d);
                    if (!s.operatesOn(date)) {
                        continue;
                    }
                    Instant departure = date.atTime(s.depTime()).atZone(zone).toInstant();
                    Timestamp dep = Timestamp.from(departure);
                    instances.add(new Object[] {Ids.newId(clock), s.id(), s.flightNo(), s.origin(), s.destination(),
                            dep, Timestamp.from(departure.plusSeconds(s.durationMin() * 60L))});
                    for (FareTemplate f : fares) {
                        buckets.add(new Object[] {Ids.newId(clock), f.cabin(), f.fareClass(), f.pricePaise(s.durationMin()),
                                f.seats(), f.seats(), s.id(), dep});
                    }
                }
            }
            int createdInstances = sum(batch.batchUpdate("""
                    INSERT INTO flight_instances (id, schedule_id, flight_no, origin, destination, departure_at, arrival_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (schedule_id, departure_at) DO NOTHING""", instances));
            // The instance id is looked up, not assumed: on a rerun the existing row keeps its id.
            int createdBuckets = sum(batch.batchUpdate("""
                    INSERT INTO fare_buckets (id, flight_instance_id, cabin, fare_class, price_paise, seats_total, seats_available)
                    SELECT ?, fi.id, ?, ?, ?, ?, ? FROM flight_instances fi WHERE fi.schedule_id = ? AND fi.departure_at = ?
                    ON CONFLICT (flight_instance_id, cabin, fare_class) DO NOTHING""", buckets));
            return new Result(createdInstances, createdBuckets);
        });
    }

    private static int sum(int[] counts) {
        int total = 0;
        for (int c : counts) {
            total += Math.max(c, 0);
        }
        return total;
    }
}
