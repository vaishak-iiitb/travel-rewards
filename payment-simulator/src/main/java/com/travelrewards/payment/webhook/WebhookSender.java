package com.travelrewards.payment.webhook;

import com.travelrewards.commons.outbox.OutboxRow;
import com.travelrewards.commons.outbox.OutboxSender;
import com.travelrewards.payment.chaos.ChaosEngine;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

/**
 * Delivers payment events to the merchant's webhook URL, from the outbox: at least once, in order,
 * stopping at the first failure (the publisher retries it on the next poll). With chaos a delivery
 * is sent twice with the same {@code Webhook-Id}, the way real gateways redeliver; receivers must
 * dedupe on that id. Signed with HMAC-SHA256 when a secret is set ({@code Webhook-Signature: t=..,v1=..},
 * see commons WebhookSignature); re-signed on every attempt, so a redelivery carries a fresh timestamp.
 */
public class WebhookSender implements OutboxSender {

    public static final String ID_HEADER = "Webhook-Id";

    private final RestClient http;
    private final URI url;
    private final ChaosEngine chaos;
    private final String secret;
    private final java.time.Clock clock;

    /** @param secret HMAC key; null or blank = unsigned (local dev only) */
    public WebhookSender(URI url, ChaosEngine chaos, String secret, java.time.Clock clock) {
        this.url = url;
        this.chaos = chaos;
        this.secret = secret == null || secret.isBlank() ? null : secret;
        this.clock = clock;
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(Duration.ofMillis(500)).build());
        factory.setReadTimeout(Duration.ofSeconds(2));
        this.http = RestClient.builder().requestFactory(factory).build();
    }

    @Override
    public void send(OutboxRow row) {
        deliver(row);
        if (chaos.duplicateWebhook()) {
            deliver(row);
        }
    }

    private void deliver(OutboxRow row) {
        var request = http.post().uri(url)
                .contentType(MediaType.APPLICATION_JSON)
                .header(ID_HEADER, row.eventId().toString());
        if (secret != null) {
            request.header(com.travelrewards.commons.security.WebhookSignature.HEADER,
                    com.travelrewards.commons.security.WebhookSignature.sign(secret, clock.instant(), row.payloadJson()));
        }
        request.body(row.payloadJson())
                .retrieve()
                .toBodilessEntity(); // non-2xx throws: the row stays unpublished and is retried
    }
}
