package com.travelrewards.payment.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Webhooks are delivered from the outbox at least once, and with chaos twice with the same
 * Webhook-Id. A receiver that fails gets the event again later, so receivers must dedupe.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "payment.api-key=test-key", "payment.webhook.poll-interval=100ms", "payment.webhook.secret=whsec_test"})
@Testcontainers
class PaymentWebhookIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    record Delivery(String webhookId, JsonNode body, String raw, String signature) {}

    static final List<Delivery> DELIVERIES = new CopyOnWriteArrayList<>();
    static final AtomicInteger FAILURES_TO_INJECT = new AtomicInteger();
    static final ObjectMapper JSON = new ObjectMapper();
    static final HttpServer RECEIVER = startReceiver();

    static HttpServer startReceiver() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/hooks", exchange -> {
                byte[] body = exchange.getRequestBody().readAllBytes();
                int status = FAILURES_TO_INJECT.getAndUpdate(n -> Math.max(0, n - 1)) > 0 ? 500 : 204;
                if (status == 204) {
                    String raw = new String(body, StandardCharsets.UTF_8);
                    DELIVERIES.add(new Delivery(exchange.getRequestHeaders().getFirst("Webhook-Id"), JSON.readTree(raw), raw,
                            exchange.getRequestHeaders().getFirst("Webhook-Signature")));
                }
                exchange.sendResponseHeaders(status, -1);
                exchange.close();
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void webhookUrl(DynamicPropertyRegistry registry) {
        registry.add("payment.webhook.url", () -> "http://127.0.0.1:" + RECEIVER.getAddress().getPort() + "/hooks");
    }

    @AfterAll
    static void stopReceiver() {
        RECEIVER.stop(0);
    }

    @Autowired TestRestTemplate http;

    @BeforeEach
    void reset() {
        FAILURES_TO_INJECT.set(0);
        put("/admin/chaos/reset", null, HttpMethod.POST);
    }

    @Test
    void eachStateChangeIsDeliveredWithItsEventId() throws Exception {
        String ref = "order-" + UUID.randomUUID();
        String id = JSON.readTree(authorize(ref).getBody()).get("payment_id").asText();
        post("/payments/" + id + "/capture", null);

        List<Delivery> mine = awaitDeliveries(ref, 2);
        assertThat(mine).extracting(d -> d.body().get("type").asText())
                .containsExactly("payment.authorized", "payment.captured");
        assertThat(mine).allSatisfy(d -> {
            assertThat(d.webhookId()).isEqualTo(d.body().get("event_id").asText());
            assertThat(d.body().get("payment").get("payment_id").asText()).isEqualTo(id);
        });
        assertThat(mine.get(1).body().get("payment").get("status").asText()).isEqualTo("CAPTURED");
    }

    /** Every delivery carries a signature over its raw body that verifies with the shared secret, and only with it. */
    @Test
    void everyDeliveryIsSignedOverItsRawBody() throws Exception {
        String ref = "order-" + UUID.randomUUID();
        authorize(ref);
        Delivery d = awaitDeliveries(ref, 1).get(0);
        assertThat(d.signature()).startsWith("t=");
        Instant now = Instant.now();
        Duration tolerance = Duration.ofMinutes(5);
        assertThat(com.travelrewards.commons.security.WebhookSignature.verify("whsec_test", d.signature(), d.raw(), now, tolerance)).isTrue();
        assertThat(com.travelrewards.commons.security.WebhookSignature.verify("wrong", d.signature(), d.raw(), now, tolerance)).isFalse();
        assertThat(com.travelrewards.commons.security.WebhookSignature.verify("whsec_test", d.signature(), d.raw() + " ", now, tolerance)).isFalse();
    }

    @Test
    void withChaosEveryWebhookArrivesTwiceWithTheSameId() throws Exception {
        put("/admin/chaos", Map.of("duplicate_webhook_pct", 1.0, "seed", 3), HttpMethod.PUT);
        String ref = "order-" + UUID.randomUUID();
        authorize(ref);

        List<Delivery> mine = awaitDeliveries(ref, 2);
        assertThat(mine).hasSize(2);
        assertThat(mine.get(0).webhookId()).isEqualTo(mine.get(1).webhookId());
        assertThat(mine.stream().map(Delivery::webhookId).distinct()).hasSize(1);
    }

    @Test
    void aFailingReceiverGetsTheEventAgainLater() throws Exception {
        FAILURES_TO_INJECT.set(3);
        String ref = "order-" + UUID.randomUUID();
        authorize(ref);
        List<Delivery> mine = awaitDeliveries(ref, 1);
        assertThat(mine.get(0).body().get("type").asText()).isEqualTo("payment.authorized");
        assertThat(FAILURES_TO_INJECT.get()).isZero();
    }

    List<Delivery> awaitDeliveries(String ref, int atLeast) throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(15));
        while (Instant.now().isBefore(deadline)) {
            List<Delivery> mine = DELIVERIES.stream()
                    .filter(d -> ref.equals(d.body().get("payment").get("merchant_ref").asText())).toList();
            if (mine.size() >= atLeast) {
                Thread.sleep(300); // catch any extra duplicate before asserting exact counts
                return DELIVERIES.stream()
                        .filter(d -> ref.equals(d.body().get("payment").get("merchant_ref").asText())).toList();
            }
            Thread.sleep(50);
        }
        throw new AssertionError("no " + atLeast + " deliveries for " + ref + " within 15s");
    }

    ResponseEntity<String> authorize(String ref) {
        ResponseEntity<String> r = post("/payments/authorizations",
                Map.of("merchant_ref", ref, "amount_paise", 10_000, "currency", "INR", "card_token", "tok_visa"));
        assertThat(r.getStatusCode().value()).isEqualTo(201);
        return r;
    }

    ResponseEntity<String> post(String path, Object body) {
        HttpHeaders h = headers();
        h.set("Idempotency-Key", UUID.randomUUID().toString());
        return http.exchange(path, HttpMethod.POST, new HttpEntity<>(body, h), String.class);
    }

    void put(String path, Object body, HttpMethod method) {
        ResponseEntity<String> r = http.exchange(path, method, new HttpEntity<>(body, headers()), String.class);
        assertThat(r.getStatusCode().value()).isEqualTo(200);
    }

    static HttpHeaders headers() {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth("test-key");
        return h;
    }
}
