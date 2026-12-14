package com.travelrewards.payment.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.travelrewards.commons.idempotency.IdempotencyService;
import com.travelrewards.commons.idempotency.IdempotentExecutor;
import com.travelrewards.commons.outbox.OutboxPublisher;
import com.travelrewards.commons.outbox.OutboxRepository;
import com.travelrewards.payment.api.ApiKeyFilter;
import com.travelrewards.payment.chaos.ChaosEngine;
import com.travelrewards.payment.domain.PaymentRepository;
import com.travelrewards.payment.domain.PaymentService;
import com.travelrewards.payment.webhook.WebhookSender;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration
@EnableConfigurationProperties(PaymentProperties.class)
public class PaymentConfig {

    private static final Logger log = LoggerFactory.getLogger(PaymentConfig.class);

    @Bean PaymentRepository paymentRepository(JdbcClient jdbc) { return new PaymentRepository(jdbc); }

    /** Authorizations that lapsed uncaptured: money the merchant believed reserved is no longer held (reconciliation). */
    @Bean io.micrometer.core.instrument.Gauge expiredAuthorizationsGauge(PaymentRepository payments, Clock clock, MeterRegistry meters) {
        return io.micrometer.core.instrument.Gauge.builder("payment.authorizations.expired_uncaptured",
                        () -> payments.countExpiredAuthorizations(clock.instant()))
                .description("AUTHORIZED payments past auth_expires_at").register(meters);
    }
    @Bean OutboxRepository outboxRepository(JdbcClient jdbc) { return new OutboxRepository(jdbc); }
    @Bean IdempotencyService idempotencyService(JdbcClient jdbc) { return new IdempotencyService(jdbc); }

    /** Nightly purge of old Idempotency-Keys (ADR-20 retention). */
    @Bean
    com.travelrewards.commons.idempotency.IdempotencyKeyCleanup idempotencyKeyCleanup(
            com.travelrewards.commons.idempotency.IdempotencyService service, java.time.Clock clock,
            io.micrometer.core.instrument.MeterRegistry meters,
            @org.springframework.beans.factory.annotation.Value("${idempotency.retention:7d}") java.time.Duration retention) {
        return new com.travelrewards.commons.idempotency.IdempotencyKeyCleanup(service, clock, retention, meters);
    }

    @Bean
    IdempotentExecutor idempotentExecutor(IdempotencyService service, DataSource dataSource, ObjectMapper mapper) {
        return new IdempotentExecutor(service, dataSource, mapper);
    }

    @Bean
    PaymentService paymentService(PaymentRepository repo, OutboxRepository outbox, ObjectMapper mapper, Clock clock,
                                  PaymentProperties props, DataSource dataSource,
                                  io.micrometer.core.instrument.MeterRegistry meters) {
        return new PaymentService(repo, outbox, mapper, clock, props.authTtl(), dataSource, meters);
    }

    @Bean
    ChaosEngine chaosEngine(PaymentProperties props, MeterRegistry meters) {
        return new ChaosEngine(props.initialChaos(), meters, ChaosEngine.threadSleep());
    }

    @Bean
    FilterRegistrationBean<ApiKeyFilter> apiKeyFilter(PaymentProperties props) {
        FilterRegistrationBean<ApiKeyFilter> reg = new FilterRegistrationBean<>(new ApiKeyFilter(
                props.apiKey() == null ? "" : props.apiKey()));
        boolean on = props.apiKey() != null && !props.apiKey().isBlank();
        reg.setEnabled(on);
        if (!on) {
            log.warn("PAYMENT_API_KEY is not set: /payments and /admin accept unauthenticated calls (local dev only)");
        }
        return reg;
    }

    /** Nightly housekeeping; off with payment.jobs.enabled=false. */
    @Configuration
    @EnableScheduling
    @ConditionalOnProperty(name = "payment.jobs.enabled", havingValue = "true", matchIfMissing = true)
    static class Housekeeping {

        private final com.travelrewards.commons.idempotency.IdempotencyKeyCleanup idempotencyCleanup;
        private final OutboxRepository outboxRepository;
        private final Clock clock;

        Housekeeping(com.travelrewards.commons.idempotency.IdempotencyKeyCleanup idempotencyCleanup,
                     OutboxRepository outboxRepository, Clock clock) {
            this.idempotencyCleanup = idempotencyCleanup;
            this.outboxRepository = outboxRepository;
            this.clock = clock;
        }

        /** ADR-13 retention: delivered webhook (outbox) rows older than 7 days (unsent rows are never deleted). */
        @Scheduled(cron = "${outbox.cleanup-cron:0 30 3 * * *}", zone = "UTC")
        void cleanupOutbox() {
            try {
                int n = outboxRepository.deletePublishedBefore(clock.instant().minus(java.time.Duration.ofDays(7)));
                log.info("outbox cleanup deleted {} delivered webhook row(s) older than 7 days", n);
            } catch (RuntimeException e) {
                log.warn("outbox cleanup failed; next run retries: {}", e.toString());
            }
        }

        @Scheduled(cron = "${idempotency.cleanup-cron:0 45 3 * * *}", zone = "UTC")
        void purgeIdempotencyKeys() {
            idempotencyCleanup.run();
        }
    }

    /** Webhook delivery runs only when a URL is configured. */
    @Configuration
    @EnableScheduling
    @ConditionalOnProperty("payment.webhook.url")
    static class Webhooks {

        private final OutboxPublisher publisher;

        Webhooks(JdbcClient jdbc, DataSource dataSource, ChaosEngine chaos, Clock clock, PaymentProperties props) {
            this.publisher = new OutboxPublisher(jdbc, dataSource, new WebhookSender(props.webhook().url(), chaos, props.webhook().secret(), clock),
                    clock, props.webhook().batchSize());
            String secret = props.webhook().secret();
            if (secret == null || secret.isBlank()) {
                log.warn("PAYMENT_WEBHOOK_SECRET is not set: webhooks are sent unsigned (local dev only)");
            }
        }

        @Bean
        OutboxPublisher webhookPublisher() {
            return publisher;
        }

        @Scheduled(fixedDelayString = "${payment.webhook.poll-interval:500ms}")
        void deliver() {
            try {
                publisher.publishBatch();
            } catch (RuntimeException e) {
                log.warn("webhook delivery batch failed; will retry: {}", e.toString());
            }
        }
    }
}
