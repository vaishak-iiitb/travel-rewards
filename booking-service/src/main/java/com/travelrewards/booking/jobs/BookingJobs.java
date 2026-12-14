package com.travelrewards.booking.jobs;

import com.travelrewards.booking.inventory.HoldService;
import com.travelrewards.booking.saga.SagaRunner;
import com.travelrewards.commons.outbox.OutboxPublisher;
import com.travelrewards.events.booking.BookingEventTypes;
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
    private final com.travelrewards.commons.idempotency.IdempotencyKeyCleanup idempotencyCleanup;
    private final com.travelrewards.commons.outbox.OutboxRepository outboxRepository;
    private final Clock clock;
    private final PaymentReconciliation paymentReconciliation;
    private final java.util.concurrent.atomic.AtomicInteger paymentMismatches = new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.atomic.AtomicInteger paymentUnchecked = new java.util.concurrent.atomic.AtomicInteger();

    public BookingJobs(HoldService holds, MeterRegistry meters, JdbcClient jdbc, DataSource dataSource, Clock clock,
                       SagaRunner sagaRunner, KafkaTemplate<String, String> kafka,
                       @Value("${booking.hold.sweep-batch:100}") int batch,
                       @Value("${booking.hold.sweep-max-batches:20}") int maxBatches,
                       @Value("${booking.saga.run-batch:50}") int sagaBatch,
                       @Value("${booking.saga.max-steps-per-run:20}") int sagaMaxSteps,
                       com.travelrewards.commons.idempotency.IdempotencyKeyCleanup idempotencyCleanup,
                       com.travelrewards.commons.outbox.OutboxRepository outboxRepository,
                       com.travelrewards.booking.clients.PaymentClient paymentClient,
                       @Value("${booking.reconciliation.limit:10000}") int reconciliationLimit) {
        this.paymentReconciliation = new PaymentReconciliation(jdbc, paymentClient, clock, reconciliationLimit);
        io.micrometer.core.instrument.Gauge.builder("booking.reconciliation.payment_mismatches", paymentMismatches, java.util.concurrent.atomic.AtomicInteger::get)
                .description("bookings whose payment state disagrees, at the last reconciliation").register(meters);
        io.micrometer.core.instrument.Gauge.builder("booking.reconciliation.payment_unchecked", paymentUnchecked, java.util.concurrent.atomic.AtomicInteger::get)
                .description("bookings the gateway could not be asked about, at the last reconciliation").register(meters);
        this.idempotencyCleanup = idempotencyCleanup;
        this.outboxRepository = outboxRepository;
        this.clock = clock;
        this.sweeper = new HoldSweeper(holds, batch, maxBatches, meters);
        this.sagaRunner = sagaRunner;
        this.sagaBatch = sagaBatch;
        this.sagaMaxSteps = sagaMaxSteps;
        this.publisher = new OutboxPublisher(jdbc, dataSource, new KafkaOutboxSender(kafka), clock, 100);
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

    @Scheduled(cron = "${idempotency.cleanup-cron:0 45 3 * * *}", zone = "UTC")
    void purgeIdempotencyKeys() {
        idempotencyCleanup.run();
    }

    /** ADR-13 retention: published outbox rows older than 7 days (unsent rows are never deleted). */
    @Scheduled(cron = "${outbox.cleanup-cron:0 30 3 * * *}", zone = "UTC")
    void cleanupOutbox() {
        try {
            int n = outboxRepository.deletePublishedBefore(clock.instant().minus(java.time.Duration.ofDays(7)));
            log.info("outbox cleanup deleted {} published row(s) older than 7 days", n);
        } catch (RuntimeException e) {
            log.warn("outbox cleanup failed; next run retries: {}", e.toString());
        }
    }

    /** Report-only payment reconciliation over the last 25 h of ended bookings (overlapping runs on purpose). */
    @Scheduled(cron = "${booking.reconciliation.cron:0 15 2 * * *}", zone = "UTC")
    void reconcilePayments() {
        try {
            PaymentReconciliation.Report r = paymentReconciliation.run(Duration.ofHours(25), Duration.ofMinutes(5));
            paymentMismatches.set(r.mismatches().size());
            paymentUnchecked.set(r.unchecked());
            log.info("payment reconciliation: {} checked, {} mismatches, {} unchecked", r.checked(), r.mismatches().size(), r.unchecked());
        } catch (RuntimeException e) {
            log.warn("payment reconciliation failed; next run retries: {}", e.toString());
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
