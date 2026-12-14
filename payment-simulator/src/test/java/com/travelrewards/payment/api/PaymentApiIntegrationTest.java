package com.travelrewards.payment.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.travelrewards.payment.testsupport.MutableClock;
import java.net.http.HttpClient;
import java.util.concurrent.CancellationException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** The simulated gateway over real HTTP and Postgres: state machine, idempotency, compensation, chaos. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "payment.api-key=test-key")
@Testcontainers
class PaymentApiIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    static final Instant START = Instant.parse("2026-06-15T10:00:00Z");
    static final MutableClock CLOCK = new MutableClock(START);

    @Test
    void aPaymentCanBeLookedUpByItsMerchantRefAndAnUnknownRefIs404() throws Exception {
        String ref = ref();
        String id = body(authorize(ref, 10_000, "tok_visa", key())).get("payment_id").asText();
        ResponseEntity<String> found = http.exchange("/payments/by-reference/" + ref, HttpMethod.GET, new HttpEntity<>(headers(null)), String.class);
        assertThat(found.getStatusCode().value()).isEqualTo(200);
        assertThat(body(found).get("payment_id").asText()).isEqualTo(id);
        assertThat(body(found).get("status").asText()).isEqualTo("AUTHORIZED");
        assertThat(http.exchange("/payments/by-reference/" + ref(), HttpMethod.GET, new HttpEntity<>(headers(null)), String.class)
                .getStatusCode().value()).isEqualTo(404);
    }

    @TestConfiguration
    static class Config {
        @Bean
        @Primary
        Clock testClock() {
            return CLOCK;
        }
    }

    @Autowired TestRestTemplate http;
    @Autowired JdbcClient jdbc;
    @Autowired io.micrometer.core.instrument.MeterRegistry meters;
    @LocalServerPort int port;
    final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void reset() {
        CLOCK.set(START);
        chaos(null);
    }

    @AfterEach
    void chaosOff() {
        chaos(null);
    }

    // ------------------------------------------------------------------ lifecycle

    @Test
    void committedOperationsAreCountedOnceAndAReplayIsNotCounted() throws Exception {
        double authorized = count("payment.authorized");
        double declined = count("payment.declined");
        String key = key();
        String ref = ref();
        authorize(ref, 50_000, "tok_visa", key);
        authorize(ref(), 50_000, "tok_decline_do_not_honor", key());
        assertThat(count("payment.authorized")).isEqualTo(authorized + 1);
        assertThat(count("payment.declined")).isEqualTo(declined + 1);
        // the same request again is replayed from the idempotency store: no new operation, no new count
        assertThat(authorize(ref, 50_000, "tok_visa", key).getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
        assertThat(count("payment.authorized")).isEqualTo(authorized + 1);
    }

    double count(String type) {
        var c = meters.find("payment.operations").tag("type", type).counter();
        return c == null ? 0 : c.count();
    }

    @Test
    void authorizeCaptureRefund() throws Exception {
        ResponseEntity<String> auth = authorize(ref(), 50_000, "tok_visa", key());
        assertThat(auth.getStatusCode().value()).isEqualTo(201);
        JsonNode p = body(auth);
        assertThat(p.get("status").asText()).isEqualTo("AUTHORIZED");
        assertThat(p.get("auth_expires_at").asText()).isEqualTo(START.plus(Duration.ofDays(7)).toString());
        String id = p.get("payment_id").asText();

        assertThat(body(op(id, "capture", key())).get("status").asText()).isEqualTo("CAPTURED");
        assertThat(body(op(id, "capture", key())).get("status").asText()).as("capture again = no-op").isEqualTo("CAPTURED");
        assertProblem(op(id, "void", key()), 409, "PAYMENT_NOT_VOIDABLE");
        assertThat(body(op(id, "refund", key())).get("status").asText()).isEqualTo("REFUNDED");
        assertThat(body(op(id, "refund", key())).get("status").asText()).isEqualTo("REFUNDED");
        assertProblem(op(id, "capture", key()), 409, "PAYMENT_NOT_CAPTURABLE");
        assertThat(body(get("/payments/" + id)).get("refunded_at").asText()).isEqualTo(START.toString());
    }

    @Test
    void voidReleasesTheHoldAndIllegalMovesAre409() throws Exception {
        String id = body(authorize(ref(), 10_000, "tok_visa", key())).get("payment_id").asText();
        assertProblem(op(id, "refund", key()), 409, "PAYMENT_NOT_REFUNDABLE");
        JsonNode voided = body(op(id, "void", key()));
        assertThat(voided.get("outcome").asText()).isEqualTo("VOIDED");
        assertThat(voided.get("payment").get("status").asText()).isEqualTo("VOIDED");
        assertThat(body(op(id, "void", key())).get("outcome").asText()).isEqualTo("ALREADY_VOIDED");
        assertProblem(op(id, "capture", key()), 409, "PAYMENT_NOT_CAPTURABLE");
    }

    @Test
    void aLapsedAuthorizationCannotBeCaptured() throws Exception {
        String id = body(authorize(ref(), 10_000, "tok_visa", key())).get("payment_id").asText();
        CLOCK.advance(Duration.ofDays(7));
        assertProblem(op(id, "capture", key()), 409, "AUTHORIZATION_EXPIRED");
        assertThat(body(op(id, "void", key())).get("outcome").asText()).as("voiding a lapsed hold is fine").isEqualTo("VOIDED");
    }

    @Test
    void declinesAre402AndReplayedNotReRolled() throws Exception {
        String key = key();
        ResponseEntity<String> first = authorize(ref(), 10_000, "tok_decline_insufficient_funds", key);
        assertThat(first.getStatusCode().value()).isEqualTo(402);
        assertThat(body(first).get("status").asText()).isEqualTo("DECLINED");
        assertThat(body(first).get("decline_code").asText()).isEqualTo("insufficient_funds");
        String id = body(first).get("payment_id").asText();

        ResponseEntity<String> again = authorize(body(first).get("merchant_ref").asText(), 10_000,
                "tok_decline_insufficient_funds", key);
        assertThat(again.getStatusCode().value()).isEqualTo(402);
        assertThat(again.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
        assertThat(body(op(id, "void", key())).get("outcome").asText()).isEqualTo("NOTHING_TO_VOID");
        assertProblem(op(id, "capture", key()), 409, "PAYMENT_NOT_CAPTURABLE");
    }

    // ------------------------------------------------------------------ idempotency and natural key

    @Test
    void oneAuthorizationPerMerchantRef() throws Exception {
        String ref = ref();
        String key = key();
        JsonNode first = body(authorize(ref, 10_000, "tok_visa", key));
        ResponseEntity<String> replay = authorize(ref, 10_000, "tok_visa", key);
        assertThat(replay.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
        assertThat(body(replay)).isEqualTo(first);

        JsonNode otherKey = body(authorize(ref, 10_000, "tok_visa", key()));
        assertThat(otherKey.get("payment_id")).as("same order, new key: same payment").isEqualTo(first.get("payment_id"));
        assertProblem(authorize(ref, 10_001, "tok_visa", key()), 409, "MERCHANT_REF_CONFLICT");
        assertProblem(authorize(ref, 10_001, "tok_visa", key), 422, "IDEMPOTENCY_KEY_REUSED");
        assertThat(paymentsFor(ref)).isEqualTo(1);
    }

    // ------------------------------------------------------------------ compensation

    @Test
    void voidOfAnUnknownAuthorizationSucceeds() throws Exception {
        ResponseEntity<String> r = op(UUID.randomUUID().toString(), "void", key());
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        assertThat(body(r).get("outcome").asText()).isEqualTo("NOTHING_TO_VOID");
        assertThat(body(r).has("payment")).isFalse();
    }

    @Test
    void voidByReferenceBeforeTheAuthorizationLandsBlocksIt() throws Exception {
        String ref = ref();
        ResponseEntity<String> v = post("/payments/void-by-reference", Map.of("merchant_ref", ref), key());
        assertThat(v.getStatusCode().value()).isEqualTo(200);
        assertThat(body(v).get("outcome").asText()).isEqualTo("NOTHING_TO_VOID");
        assertProblem(authorize(ref, 10_000, "tok_visa", key()), 409, "REFERENCE_VOIDED");
        assertThat(paymentsFor(ref)).isZero();
    }

    @Test
    void voidByReferenceVoidsAnExistingAuthorization() throws Exception {
        String ref = ref();
        authorize(ref, 10_000, "tok_visa", key());
        JsonNode v = body(post("/payments/void-by-reference", Map.of("merchant_ref", ref), key()));
        assertThat(v.get("outcome").asText()).isEqualTo("VOIDED");
        assertThat(v.get("payment").get("merchant_ref").asText()).isEqualTo(ref);
    }

    /**
     * Invariant 5 (no orphan authorization) under a race: the saga's compensating void-by-reference
     * against a late authorization for the same order. Whatever the interleaving, the order ends with
     * no live hold. Break-it: without the per-reference advisory lock in voidByReference, the void can
     * miss the uncommitted authorization and the authorization can miss the tombstone.
     */
    @Test
    void aLateAuthorizationRacingTheVoidNeverLeavesALiveHold() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        int authorizedThenVoided = 0;
        int refused = 0;
        try {
            for (int i = 0; i < 40; i++) {
                String ref = ref();
                CyclicBarrier barrier = new CyclicBarrier(2);
                Future<ResponseEntity<String>> auth = pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    return authorize(ref, 10_000, "tok_visa", key());
                });
                Future<ResponseEntity<String>> voidRef = pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    return post("/payments/void-by-reference", Map.of("merchant_ref", ref), key());
                });
                int authStatus = auth.get(10, TimeUnit.SECONDS).getStatusCode().value();
                assertThat(voidRef.get(10, TimeUnit.SECONDS).getStatusCode().value()).isEqualTo(200);

                List<String> statuses = jdbc.sql("SELECT status FROM payments WHERE merchant_ref = :r")
                        .param("r", ref).query(String.class).list();
                assertThat(statuses).as("no live hold for " + ref).doesNotContain("AUTHORIZED");
                if (authStatus == 201) {
                    assertThat(statuses).containsExactly("VOIDED");
                    authorizedThenVoided++;
                } else {
                    assertThat(authStatus).isEqualTo(409);
                    assertThat(statuses).isEmpty();
                    refused++;
                }
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(authorizedThenVoided + refused).isEqualTo(40);
    }

    @Test
    void captureRacingVoidEndsInExactlyOneOfThem() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 20; i++) {
                String id = body(authorize(ref(), 10_000, "tok_visa", key())).get("payment_id").asText();
                CyclicBarrier barrier = new CyclicBarrier(2);
                Future<ResponseEntity<String>> capture = pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    return op(id, "capture", key());
                });
                Future<ResponseEntity<String>> voidIt = pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    return op(id, "void", key());
                });
                int c = capture.get(10, TimeUnit.SECONDS).getStatusCode().value();
                int v = voidIt.get(10, TimeUnit.SECONDS).getStatusCode().value();
                String status = body(get("/payments/" + id)).get("status").asText();
                if (status.equals("CAPTURED")) {
                    assertThat(c).isEqualTo(200);
                    assertThat(v).isEqualTo(409);
                } else {
                    assertThat(status).isEqualTo("VOIDED");
                    assertThat(v).isEqualTo(200);
                    assertThat(c).isEqualTo(409);
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    // ------------------------------------------------------------------ chaos

    @Test
    void chaosOutcomesAreDeterministicForASeed() throws Exception {
        List<Integer> firstRun = runAuthorizations(42, 20);
        List<Integer> secondRun = runAuthorizations(42, 20);
        List<Integer> otherSeed = runAuthorizations(7, 20);
        assertThat(firstRun).isEqualTo(secondRun);
        assertThat(firstRun).contains(201, 402);
        assertThat(otherSeed).isNotEqualTo(firstRun);
    }

    @Test
    void anInjected503HappensBeforeAnyEffectSoARetrySucceeds() throws Exception {
        String ref = ref();
        String key = key();
        chaos(Map.of("error_pct", 1.0, "seed", 1));
        assertProblem(authorize(ref, 10_000, "tok_visa", key), 503, "GATEWAY_UNAVAILABLE");
        assertThat(paymentsFor(ref)).isZero();
        chaos(null);
        ResponseEntity<String> retry = authorize(ref, 10_000, "tok_visa", key);
        assertThat(retry.getStatusCode().value()).isEqualTo(201);
        assertThat(retry.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("false");
    }

    /** The ambiguous timeout: the caller gives up, the gateway did it anyway; the retry learns the truth. */
    @Test
    void aDroppedResponseCommitsTheEffectAndTheRetryReplaysIt() throws Exception {
        String ref = ref();
        String key = key();
        chaos(Map.of("drop_response_pct", 1.0, "drop_response_hold_ms", 1500, "seed", 1));
        RestClient impatient = client(Duration.ofMillis(300));
        assertThatThrownBy(() -> impatient.post().uri("/payments/authorizations")
                .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("merchant_ref", ref, "amount_paise", 10_000, "currency", "INR", "card_token", "tok_visa"))
                .retrieve().toBodilessEntity())
                // Spring's JDK client reports its read timeout either way, depending on when the
                // timer fires relative to the exchange: both mean "the caller gave up, no response".
                .isInstanceOfAny(ResourceAccessException.class, CancellationException.class);

        chaos(null);
        Thread.sleep(1600); // let the held response finish so the effect is visibly committed
        assertThat(paymentsFor(ref)).as("the gateway did it, though the caller never heard").isEqualTo(1);
        ResponseEntity<String> retry = authorize(ref, 10_000, "tok_visa", key);
        assertThat(retry.getStatusCode().value()).isEqualTo(201);
        assertThat(retry.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
        assertThat(paymentsFor(ref)).isEqualTo(1);
    }

    @Test
    void chaosSettingsAreValidated() throws Exception {
        ResponseEntity<String> bad = http.exchange("/admin/chaos", HttpMethod.PUT,
                new HttpEntity<>(Map.of("decline_pct", 1.5), headers(null)), String.class);
        assertProblem(bad, 422, "VALIDATION_FAILED");
        assertThat(body(bad).get("fields").has("decline_pct")).isTrue();
    }

    // ------------------------------------------------------------------ edges

    @Test
    void cardNumbersAreRefusedAndTheApiKeyIsRequired() throws Exception {
        assertProblem(authorize(ref(), 10_000, "4111 1111 1111 1111", key()), 422, "PAN_NOT_ACCEPTED");
        assertProblem(authorize(ref(), 10_000, "visa", key()), 422, "INVALID_CARD_TOKEN");
        assertProblem(authorize(ref(), 0, "tok_visa", key()), 422, "VALIDATION_FAILED");
        assertProblem(authorize(ref(), 10_000, "tok_visa", null), 400, "IDEMPOTENCY_KEY_REQUIRED");

        HttpHeaders noKey = new HttpHeaders();
        noKey.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> r = http.exchange("/payments/authorizations", HttpMethod.POST,
                new HttpEntity<>(Map.of("merchant_ref", ref()), noKey), String.class);
        assertProblem(r, 401, "UNAUTHENTICATED");
        assertThat(http.getForEntity("/actuator/health", String.class).getStatusCode().value()).isEqualTo(200);
    }

    // ------------------------------------------------------------------ helpers

    List<Integer> runAuthorizations(long seed, int n) {
        chaos(Map.of("decline_pct", 0.5, "seed", seed));
        List<Integer> statuses = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            statuses.add(authorize(ref(), 10_000, "tok_visa", key()).getStatusCode().value());
        }
        chaos(null);
        return statuses;
    }

    void chaos(Map<String, Object> settings) {
        ResponseEntity<String> r = settings == null
                ? http.exchange("/admin/chaos/reset", HttpMethod.POST, new HttpEntity<>(headers(null)), String.class)
                : http.exchange("/admin/chaos", HttpMethod.PUT, new HttpEntity<>(new HashMap<>(settings), headers(null)), String.class);
        assertThat(r.getStatusCode().value()).as(r.getBody()).isEqualTo(200);
    }

    int paymentsFor(String ref) {
        return jdbc.sql("SELECT COUNT(*)::int FROM payments WHERE merchant_ref = :r").param("r", ref).query(Integer.class).single();
    }

    RestClient client(Duration readTimeout) {
        JdkClientHttpRequestFactory f = new JdkClientHttpRequestFactory(HttpClient.newHttpClient());
        f.setReadTimeout(readTimeout);
        return RestClient.builder().baseUrl("http://localhost:" + port).requestFactory(f)
                .defaultHeader("Authorization", "Bearer test-key").build();
    }

    ResponseEntity<String> authorize(String ref, long amount, String token, String key) {
        return post("/payments/authorizations",
                Map.of("merchant_ref", ref, "amount_paise", amount, "currency", "INR", "card_token", token), key);
    }

    ResponseEntity<String> op(String id, String op, String key) {
        return post("/payments/" + id + "/" + op, null, key);
    }

    ResponseEntity<String> post(String path, Object body, String key) {
        return http.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers(key)), String.class);
    }

    ResponseEntity<String> get(String path) {
        return http.exchange(path, HttpMethod.GET, new HttpEntity<>(headers(null)), String.class);
    }

    static HttpHeaders headers(String key) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth("test-key");
        if (key != null) {
            h.set("Idempotency-Key", key);
        }
        return h;
    }

    void assertProblem(ResponseEntity<String> r, int status, String code) throws Exception {
        assertThat(r.getStatusCode().value()).as(r.getBody()).isEqualTo(status);
        assertThat(body(r).get("error_code").asText()).as(r.getBody()).isEqualTo(code);
    }

    JsonNode body(ResponseEntity<String> r) throws Exception {
        return json.readTree(r.getBody());
    }

    static String ref() {
        return "order-" + UUID.randomUUID();
    }

    static String key() {
        return UUID.randomUUID().toString();
    }
}
