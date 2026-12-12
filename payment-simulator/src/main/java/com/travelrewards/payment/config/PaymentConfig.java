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
    @Bean OutboxRepository outboxRepository(JdbcClient jdbc) { return new OutboxRepository(jdbc); }
    @Bean IdempotencyService idempotencyService(JdbcClient jdbc) { return new IdempotencyService(jdbc); }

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

    /** Webhook delivery runs only when a URL is configured. */
    @Configuration
    @EnableScheduling
    @ConditionalOnProperty("payment.webhook.url")
    static class Webhooks {

        private final OutboxPublisher publisher;

        Webhooks(JdbcClient jdbc, DataSource dataSource, ChaosEngine chaos, Clock clock, PaymentProperties props) {
            this.publisher = new OutboxPublisher(jdbc, dataSource, new WebhookSender(props.webhook().url(), chaos),
                    clock, props.webhook().batchSize());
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
