package com.travelrewards.booking.jobs;

import com.travelrewards.booking.saga.SagaRepository;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * State gauges, read from the database at scrape time (ADR-24). Registered whether or not this
 * instance runs the jobs: any instance can report on the shared tables.
 * <ul>
 *   <li>{@code booking.holds.active}: seats currently held.</li>
 *   <li>{@code booking.saga.stuck}: unfinished sagas older than {@code booking.saga.stuck-after}. Alert on {@code > 0}.</li>
 *   <li>{@code booking.saga.in_flight}: unfinished sagas, any age.</li>
 *   <li>{@code booking.outbox.unpublished} and {@code booking.outbox.lag.seconds} (age of the oldest unpublished row).</li>
 * </ul>
 */
@Component
public class BookingMetrics {

    public BookingMetrics(MeterRegistry meters, JdbcClient jdbc, SagaRepository sagas, Clock clock,
                          @Value("${booking.saga.stuck-after:15m}") Duration stuckAfter) {
        Gauge.builder("booking.holds.active", () -> jdbc.sql("SELECT COUNT(*) FROM holds WHERE status = 'ACTIVE'")
                        .query(Long.class).single())
                .description("ACTIVE holds right now").register(meters);
        Gauge.builder("booking.saga.stuck", () -> sagas.countStuck(clock.instant().minus(stuckAfter)))
                .description("unfinished sagas whose booking is older than booking.saga.stuck-after; alert when > 0")
                .register(meters);
        Gauge.builder("booking.saga.in_flight", () -> jdbc.sql(
                        "SELECT COUNT(*) FROM saga_instances WHERE state NOT IN ('CONFIRMED', 'COMPENSATED', 'CANCELLED')").query(Long.class).single())
                .description("unfinished sagas").register(meters);
        Gauge.builder("booking.outbox.unpublished", () -> jdbc.sql("SELECT COUNT(*) FROM outbox WHERE published_at IS NULL")
                        .query(Long.class).single())
                .description("outbox rows not yet sent to Kafka").register(meters);
        Gauge.builder("booking.outbox.lag.seconds", () -> jdbc.sql("""
                        SELECT COALESCE(EXTRACT(EPOCH FROM (:now - MIN(created_at))), 0) FROM outbox WHERE published_at IS NULL""")
                        .param("now", Timestamp.from(clock.instant())).query(Double.class).single())
                .description("age of the oldest unpublished outbox row").register(meters);
    }
}
