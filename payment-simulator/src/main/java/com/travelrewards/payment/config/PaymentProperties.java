package com.travelrewards.payment.config;

import com.travelrewards.payment.chaos.ChaosSettings;
import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * @param apiKey  gateway secret (PAYMENT_API_KEY); blank = no check (local dev only)
 * @param authTtl how long an uncaptured authorization holds funds
 * @param webhook where events go; no URL = events stay in the outbox, unsent
 * @param chaos   failure injection at startup; change at runtime with PUT /admin/chaos
 */
@ConfigurationProperties("payment")
public record PaymentProperties(
        String apiKey,
        @DefaultValue("7d") Duration authTtl,
        @DefaultValue Webhook webhook,
        ChaosSettings chaos) {

    /** @param secret HMAC key for Webhook-Signature (PAYMENT_WEBHOOK_SECRET); blank = unsigned, local dev only */
    public record Webhook(URI url, @DefaultValue("500ms") Duration pollInterval, @DefaultValue("50") int batchSize, String secret) {}

    public ChaosSettings initialChaos() {
        return chaos == null ? ChaosSettings.off() : chaos;
    }
}
