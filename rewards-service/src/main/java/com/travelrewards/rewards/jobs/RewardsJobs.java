package com.travelrewards.rewards.jobs;

import com.travelrewards.commons.outbox.OutboxPublisher;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Scheduled background work for rewards-service. Every job is safe to run
 * on several instances at once: the outbox publisher elects a leader with an
 * advisory lock, and expiry and the sweeper guard every change with row state
 * under row locks. Exceptions are caught and logged so one bad run never
 * kills the schedule.
 *
 * <p>Metrics: {@code rewards.outbox.unpublished}, {@code rewards.outbox.lag.seconds},
 * {@code rewards.outbox.published}, {@code rewards.coins.expired},
 * {@code rewards.reservations.swept}, {@code rewards.reconciliation.mismatches},
 * {@code rewards.reconciliation.expired_unswept}.
 */
public class RewardsJobs {

    private static final Logger log = LoggerFactory.getLogger(RewardsJobs.class);

    private final OutboxPublisher publisher;
    private final CoinExpiryService expiry;
    private final ReservationSweeper sweeper;
    private final ReconciliationService reconciliation;
    private final MeterRegistry registry;
    private final AtomicLong mismatches = new AtomicLong();
    private final AtomicLong expiredUnswept = new AtomicLong();

    public RewardsJobs(OutboxPublisher publisher, CoinExpiryService expiry, ReservationSweeper sweeper,
                       ReconciliationService reconciliation, MeterRegistry registry) {
        this.publisher = publisher;
        this.expiry = expiry;
        this.sweeper = sweeper;
        this.reconciliation = reconciliation;
        this.registry = registry;
        Gauge.builder("rewards.outbox.unpublished", publisher, p -> p.unpublishedCount()).register(registry);
        Gauge.builder("rewards.outbox.lag.seconds", publisher, p -> p.oldestUnpublishedAge().toMillis() / 1000.0).register(registry);
        Gauge.builder("rewards.reconciliation.mismatches", mismatches, AtomicLong::get).register(registry);
        Gauge.builder("rewards.reconciliation.expired_unswept", expiredUnswept, AtomicLong::get).register(registry);
    }

    @Scheduled(fixedDelayString = "${rewards.jobs.outbox-interval:200ms}")
    public void publishOutbox() {
        try {
            int n;
            do {
                n = publisher.publishBatch();
                registry.counter("rewards.outbox.published").increment(n);
            } while (n > 0);
        } catch (RuntimeException e) {
            log.warn("Outbox publish run failed: {}", e.toString());
        }
    }

    @Scheduled(fixedDelayString = "${rewards.jobs.expiry-interval:1m}")
    public void expireCoins() {
        try {
            CoinExpiryService.Result r;
            do {
                r = expiry.expireDue(100);
                registry.counter("rewards.coins.expired").increment(r.coins());
            } while (r.users() > 0);
        } catch (RuntimeException e) {
            log.warn("Coin expiry run failed: {}", e.toString());
        }
    }

    @Scheduled(fixedDelayString = "${rewards.jobs.sweeper-interval:30s}")
    public void sweepReservations() {
        try {
            int n;
            do {
                n = sweeper.sweep(100);
                registry.counter("rewards.reservations.swept").increment(n);
            } while (n > 0);
        } catch (RuntimeException e) {
            log.warn("Reservation sweep failed: {}", e.toString());
        }
    }

    @Scheduled(cron = "${rewards.jobs.reconciliation-cron:0 0 2 * * *}", zone = "UTC")
    public void reconcile() {
        runReconciliation();
    }

    /** Also callable on demand (tests, ops). */
    public ReconciliationService.Report runReconciliation() {
        ReconciliationService.Report report = reconciliation.run();
        mismatches.set(report.mismatches());
        expiredUnswept.set(report.expiredUnswept());
        return report;
    }

    @Scheduled(cron = "${rewards.jobs.outbox-cleanup-cron:0 30 3 * * *}", zone = "UTC")
    public void cleanupOutbox() {
        try {
            int deleted = publisher.cleanup(Duration.ofDays(7));
            log.info("Outbox cleanup deleted {} published row(s) older than 7 days", deleted);
        } catch (RuntimeException e) {
            log.warn("Outbox cleanup failed: {}", e.toString());
        }
    }
}
