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
 * dedupe on that id. Not signed: a real gateway signs webhooks (HMAC); noted in payments-domain.md.
 */
public class WebhookSender implements OutboxSender {

    public static final String ID_HEADER = "Webhook-Id";

    private final RestClient http;
    private final URI url;
    private final ChaosEngine chaos;

    public WebhookSender(URI url, ChaosEngine chaos) {
        this.url = url;
        this.chaos = chaos;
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
        http.post().uri(url)
                .contentType(MediaType.APPLICATION_JSON)
                .header(ID_HEADER, row.eventId().toString())
                .body(row.payloadJson())
                .retrieve()
                .toBodilessEntity(); // non-2xx throws: the row stays unpublished and is retried
    }
}
