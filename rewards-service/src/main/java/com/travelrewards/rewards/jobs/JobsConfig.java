package com.travelrewards.rewards.jobs;

import com.travelrewards.commons.outbox.OutboxPublisher;
import com.travelrewards.commons.outbox.OutboxRepository;
import com.travelrewards.rewards.ledger.LedgerAccountRepository;
import com.travelrewards.rewards.ledger.LedgerService;
import com.travelrewards.rewards.wallet.ReservationService;
import com.travelrewards.rewards.wallet.WalletRepository;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import javax.sql.DataSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;

/** S11 jobs. The services are always available as beans; scheduling them is switched by {@code rewards.jobs.enabled}. */
@Configuration
public class JobsConfig {

    @Bean
    OutboxPublisher outboxPublisher(JdbcClient jdbc, DataSource dataSource, KafkaTemplate<String, String> kafka, Clock clock) {
        return new OutboxPublisher(jdbc, dataSource, new KafkaOutboxSender(kafka), clock, 100);
    }

    @Bean
    CoinExpiryService coinExpiryService(JdbcClient jdbc, WalletRepository wallets, LedgerService ledger,
                                        LedgerAccountRepository accounts, OutboxRepository outbox, Clock clock,
                                        DataSource dataSource) {
        return new CoinExpiryService(jdbc, wallets, ledger, accounts, outbox, clock, dataSource);
    }

    @Bean
    ReservationSweeper reservationSweeper(JdbcClient jdbc, ReservationService reservations, Clock clock) {
        return new ReservationSweeper(jdbc, reservations, clock);
    }

    @Bean
    ReconciliationService reconciliationService(JdbcClient jdbc, Clock clock) {
        return new ReconciliationService(jdbc, clock);
    }

    /** Nightly purge of old Idempotency-Keys (ADR-20 retention). */
    @Bean
    com.travelrewards.commons.idempotency.IdempotencyKeyCleanup idempotencyKeyCleanup(
            com.travelrewards.commons.idempotency.IdempotencyService service, java.time.Clock clock,
            io.micrometer.core.instrument.MeterRegistry meters,
            @org.springframework.beans.factory.annotation.Value("${idempotency.retention:7d}") java.time.Duration retention) {
        return new com.travelrewards.commons.idempotency.IdempotencyKeyCleanup(service, clock, retention, meters);
    }

    @Bean
    RewardsJobs rewardsJobs(OutboxPublisher publisher, CoinExpiryService expiry, ReservationSweeper sweeper,
                            ReconciliationService reconciliation, MeterRegistry registry) {
        return new RewardsJobs(publisher, expiry, sweeper, reconciliation, registry);
    }

    @Configuration
    @EnableScheduling
    @ConditionalOnProperty(name = "rewards.jobs.enabled", havingValue = "true", matchIfMissing = true)
    static class Scheduling {

        private final com.travelrewards.commons.idempotency.IdempotencyKeyCleanup idempotencyCleanup;
        private final com.travelrewards.commons.outbox.ProcessedMessageRepository processedMessages;
        private final java.time.Clock clock;
        private final java.time.Duration processedRetention;

        Scheduling(com.travelrewards.commons.idempotency.IdempotencyKeyCleanup idempotencyCleanup,
                   com.travelrewards.commons.outbox.ProcessedMessageRepository processedMessages, java.time.Clock clock,
                   @org.springframework.beans.factory.annotation.Value("${rewards.jobs.processed-messages-retention:30d}") java.time.Duration processedRetention) {
            this.idempotencyCleanup = idempotencyCleanup;
            this.processedMessages = processedMessages;
            this.clock = clock;
            this.processedRetention = processedRetention;
        }

        /** Consumer dedupe rows older than the retention (default 30 d, well past Kafka's 7 d retention and DLQ replay). */
        @org.springframework.scheduling.annotation.Scheduled(cron = "${rewards.jobs.processed-messages-cleanup-cron:0 0 4 * * *}", zone = "UTC")
        void purgeProcessedMessages() {
            try {
                int n = processedMessages.deleteProcessedBefore(clock.instant().minus(processedRetention));
                org.slf4j.LoggerFactory.getLogger(JobsConfig.class).info("processed_messages cleanup deleted {} row(s) older than {}", n, processedRetention);
            } catch (RuntimeException e) {
                org.slf4j.LoggerFactory.getLogger(JobsConfig.class).warn("processed_messages cleanup failed; next run retries: {}", e.toString());
            }
        }

        @org.springframework.scheduling.annotation.Scheduled(cron = "${idempotency.cleanup-cron:0 45 3 * * *}", zone = "UTC")
        void purgeIdempotencyKeys() {
            idempotencyCleanup.run();
        }
    }
}
