package com.travelrewards.booking.jobs;

import com.travelrewards.booking.inventory.HoldService;
import com.travelrewards.booking.saga.SagaRepository;
import com.travelrewards.booking.saga.SagaRunner;
import com.travelrewards.commons.outbox.OutboxPublisher;
import com.travelrewards.events.booking.BookingEventTypes;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import javax.sql.DataSource;
import org.apache.kafka.clients.admin.NewTopic;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Background jobs: the hold sweeper (S17), saga recovery and the outbox publisher (S22). Off with
 * booking.jobs.enabled=false (tests drive each piece directly). Every job is safe on several
 * instances at once: SKIP LOCKED for holds, the version+lease claim for sagas, an advisory lock for
 * the publisher.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "booking.jobs.enabled", havingValue = "true", matchIfMissing = true)
public class BookingJobs {

    private static final Logger log = LoggerFactory.getLogger(BookingJobs.class);

    private final HoldSweeper sweeper;
    private final SagaRunner sagaRunner;
    private final OutboxPublisher publisher;
    private final int sagaBatch;
    private final int sagaMaxSteps;

    public BookingJobs(HoldService holds, MeterRegistry meters, JdbcClient jdbc, DataSource dataSource, Clock clock,
                       SagaRunner sagaRunner, SagaRepository sagas, KafkaTemplate<String, String> kafka,
                       @Value("${booking.hold.sweep-batch:100}") int batch,
                       @Value("${booking.hold.sweep-max-batches:20}") int maxBatches,
                       @Value("${booking.saga.run-batch:50}") int sagaBatch,
                       @Value("${booking.saga.max-steps-per-run:20}") int sagaMaxSteps,
                       @Value("${booking.saga.stuck-after:15m}") Duration stuckAfter) {
        this.sweeper = new HoldSweeper(holds, batch, maxBatches, meters);
        this.sagaRunner = sagaRunner;
        this.sagaBatch = sagaBatch;
        this.sagaMaxSteps = sagaMaxSteps;
        this.publisher = new OutboxPublisher(jdbc, dataSource, new KafkaOutboxSender(kafka), clock, 100);
        Gauge.builder("booking.holds.active", () -> jdbc.sql("SELECT COUNT(*) FROM holds WHERE status = 'ACTIVE'")
                        .query(Long.class).single())
                .description("ACTIVE holds right now").register(meters);
        Gauge.builder("booking.saga.stuck", () -> sagas.countStuck(clock.instant().minus(stuckAfter)))
                .description("unfinished sagas whose booking is older than booking.saga.stuck-after; alert when > 0")
                .register(meters);
    }

    /** 3 partitions, keyed by booking id: one booking's events stay in order. */
    @Bean
    NewTopic bookingEventsTopic() {
        return TopicBuilder.name(BookingEventTypes.TOPIC).partitions(3).replicas(1).build();
    }

    @Bean
    HoldSweeper holdSweeper() {
        return sweeper;
    }

    @Scheduled(fixedDelayString = "${booking.hold.sweep-interval:5s}", initialDelayString = "${booking.hold.sweep-interval:5s}")
    void sweepHolds() {
        try {
            int n = sweeper.sweep();
            if (n > 0) {
                log.info("hold sweeper expired {} holds", n);
            }
        } catch (RuntimeException e) {
            log.warn("hold sweep failed; next run retries: {}", e.toString());
        }
    }

    /** Recovery: new sagas the kick-off missed, retries whose backoff passed, and sagas whose worker died (lease ran out). */
    @Scheduled(fixedDelayString = "${booking.saga.run-interval:1s}", initialDelayString = "${booking.saga.run-interval:1s}")
    void runDueSagas() {
        try {
            sagaRunner.runDue(sagaBatch, sagaMaxSteps);
        } catch (RuntimeException e) {
            log.warn("saga recovery run failed; next run retries: {}", e.toString());
        }
    }

    @Scheduled(fixedDelayString = "${booking.outbox.publish-interval:500ms}")
    void publishOutbox() {
        try {
            publisher.publishBatch();
        } catch (RuntimeException e) {
            log.warn("outbox publish failed; next run retries: {}", e.toString());
        }
    }
}
