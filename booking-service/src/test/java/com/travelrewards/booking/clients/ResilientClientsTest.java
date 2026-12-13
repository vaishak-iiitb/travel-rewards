package com.travelrewards.booking.clients;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import com.travelrewards.commons.security.JwtSupport;
import com.travelrewards.commons.security.PemKeys;
import com.travelrewards.commons.security.ServiceTokenIssuer;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.security.KeyPair;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;

/** The rewards and payment adapters against WireMock: timeouts, 5xx, 4xx, faults, the breaker and the bulkhead. */
class ResilientClientsTest {

    static WireMockServer wm;
    static final ObjectMapper JSON = new ObjectMapper();
    static final KeyPair SERVICE_KEYS = PemKeys.generate();
    static final UUID PAYMENT_ID = UUID.fromString("01900000-0000-7000-8000-00000000aaaa");
    static final UUID RESERVATION_ID = UUID.fromString("01900000-0000-7000-8000-00000000bbbb");

    /** Short timeouts and a small breaker so the tests run in seconds. */
    static final ResilienceSettings FAST = new ResilienceSettings(Duration.ofMillis(200), Duration.ofMillis(300), 3,
            Duration.ofMillis(10), 4, 4, 50f, Duration.ofMillis(300), 2, Duration.ofMillis(20));

    SimpleMeterRegistry meters;

    @BeforeAll
    static void start() {
        wm = new WireMockServer(options().dynamicPort().containerThreads(40));
        wm.start();
    }

    @AfterAll
    static void stop() {
        wm.stop();
    }

    @BeforeEach
    void reset() {
        wm.resetAll();
        meters = new SimpleMeterRegistry();
    }

    ResilientHttp http(String name, ResilienceSettings s) {
        return new ResilientHttp(name, wm.baseUrl(), s, JSON, meters);
    }

    PaymentClient payments(ResilienceSettings s) {
        return new HttpPaymentClient(http("payment", s), "test-key");
    }

    RewardsClient rewards(ResilienceSettings s) {
        JwtSupport.encoder((RSAPublicKey) SERVICE_KEYS.getPublic(), (RSAPrivateKey) SERVICE_KEYS.getPrivate(), "svc");
        ServiceTokenIssuer issuer = new ServiceTokenIssuer(
                JwtSupport.encoder((RSAPublicKey) SERVICE_KEYS.getPublic(), (RSAPrivateKey) SERVICE_KEYS.getPrivate(), "svc"),
                Clock.systemUTC(), "booking-service", "rewards-service", List.of("rewards:reserve"), Duration.ofMinutes(5));
        return new HttpRewardsClient(http("rewards", s), issuer);
    }

    static String paymentJson(String status, String decline) {
        return "{\"payment_id\":\"" + PAYMENT_ID + "\",\"status\":\"" + status + "\""
                + (decline == null ? "" : ",\"decline_code\":\"" + decline + "\"") + "}";
    }

    static String reservationJson() {
        return "{\"reservation_id\":\"" + RESERVATION_ID + "\",\"status\":\"RESERVED\",\"amount\":30}";
    }

    // --- retries and the ambiguous timeout ---

    @Test
    void aTimeoutIsRetriedWithTheSameKeyAndTheRetrySucceeds() {
        wm.stubFor(post(urlEqualTo("/payments/authorizations")).inScenario("slow-then-ok").whenScenarioStateIs(Scenario.STARTED)
                .willReturn(aResponse().withFixedDelay(800).withStatus(201).withBody(paymentJson("AUTHORIZED", null)))
                .willSetStateTo("ok"));
        wm.stubFor(post(urlEqualTo("/payments/authorizations")).inScenario("slow-then-ok").whenScenarioStateIs("ok")
                .willReturn(aResponse().withStatus(201).withHeader("Content-Type", "application/json")
                        .withBody(paymentJson("AUTHORIZED", null))));

        RemoteResult<PaymentClient.Payment> r = payments(FAST).authorize("bk-1", 10_000, "tok_visa", "saga-1-authorize");

        assertThat(r).isEqualTo(new RemoteResult.Ok<>(new PaymentClient.Payment(PAYMENT_ID, "AUTHORIZED", null)));
        List<LoggedRequest> sent = wm.findAll(postRequestedFor(urlEqualTo("/payments/authorizations")));
        assertThat(sent).hasSize(2);
        assertThat(keys(sent)).containsExactly("saga-1-authorize");
        assertThat(sent.get(0).getHeader("Authorization")).isEqualTo("Bearer test-key");
    }

    @Test
    void whenEveryAttemptTimesOutTheOutcomeIsUnknownAndSaysSo() {
        wm.stubFor(post(urlEqualTo("/payments/authorizations")).willReturn(aResponse().withFixedDelay(800).withStatus(201)));
        RemoteResult<PaymentClient.Payment> r = payments(FAST).authorize("bk-2", 10_000, "tok_visa", "k2");
        assertThat(r).isInstanceOfSatisfying(RemoteResult.Unavailable.class, u -> assertThat(u.maybeExecuted()).isTrue());
        assertThat(wm.findAll(postRequestedFor(urlEqualTo("/payments/authorizations")))).hasSize(3);
    }

    @Test
    void aKeyStillInProgressAndA503AreRetried() {
        wm.stubFor(post(urlEqualTo("/internal/reservations")).inScenario("busy").whenScenarioStateIs(Scenario.STARTED)
                .willReturn(aResponse().withStatus(409).withBody("{\"error_code\":\"IDEMPOTENCY_KEY_IN_PROGRESS\"}"))
                .willSetStateTo("503"));
        wm.stubFor(post(urlEqualTo("/internal/reservations")).inScenario("busy").whenScenarioStateIs("503")
                .willReturn(aResponse().withStatus(503)).willSetStateTo("ok"));
        wm.stubFor(post(urlEqualTo("/internal/reservations")).inScenario("busy").whenScenarioStateIs("ok")
                .willReturn(aResponse().withStatus(201).withBody(reservationJson())));

        RemoteResult<RewardsClient.Reservation> r = rewards(FAST).reserve(UUID.randomUUID(), 30, "bk-3", 3600, "saga-3-reserve");

        assertThat(r).isEqualTo(new RemoteResult.Ok<>(new RewardsClient.Reservation(RESERVATION_ID, "RESERVED", 30)));
        assertThat(keys(wm.findAll(postRequestedFor(urlEqualTo("/internal/reservations"))))).containsExactly("saga-3-reserve");
    }

    // --- terminal answers ---

    @Test
    void a4xxIsTerminalNotRetriedAndNotHeldAgainstTheBreaker() {
        wm.stubFor(post(urlEqualTo("/internal/reservations")).willReturn(aResponse().withStatus(409)
                .withBody("{\"error_code\":\"INSUFFICIENT_BALANCE\",\"detail\":\"only 3 available\"}")));
        ResilientHttp http = http("rewards", FAST);
        RewardsClient client = new HttpRewardsClient(http, issuer());
        for (int i = 0; i < 10; i++) {
            assertThat(client.reserve(UUID.randomUUID(), 30, "bk-4", 3600, "k4-" + i))
                    .isEqualTo(new RemoteResult.Rejected<>(409, "INSUFFICIENT_BALANCE", "only 3 available"));
        }
        assertThat(wm.findAll(postRequestedFor(urlEqualTo("/internal/reservations")))).hasSize(10);
        assertThat(http.breakerState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    void aDeclineIsABusinessAnswerNotAFailure() {
        wm.stubFor(post(urlEqualTo("/payments/authorizations")).willReturn(aResponse().withStatus(402)
                .withBody(paymentJson("DECLINED", "insufficient_funds"))));
        assertThat(payments(FAST).authorize("bk-5", 10_000, "tok_decline_insufficient_funds", "k5"))
                .isEqualTo(new RemoteResult.Ok<>(new PaymentClient.Payment(PAYMENT_ID, "DECLINED", "insufficient_funds")));
        assertThat(wm.findAll(postRequestedFor(urlEqualTo("/payments/authorizations")))).hasSize(1);
    }

    /** The reconciliation lookup: 200 is the payment, 404 means none exists, an outage is Unavailable (never "none"). */
    @Test
    void findByReferenceTellsAPaymentFromNoPaymentFromNoAnswer() {
        wm.stubFor(com.github.tomakehurst.wiremock.client.WireMock.get(urlEqualTo("/payments/by-reference/bk-7"))
                .withHeader("Authorization", equalTo("Bearer test-key"))
                .willReturn(aResponse().withStatus(200).withBody(paymentJson("CAPTURED", null))));
        wm.stubFor(com.github.tomakehurst.wiremock.client.WireMock.get(urlEqualTo("/payments/by-reference/bk-8"))
                .willReturn(aResponse().withStatus(404).withBody("{\"error_code\":\"NOT_FOUND\"}")));
        wm.stubFor(com.github.tomakehurst.wiremock.client.WireMock.get(urlEqualTo("/payments/by-reference/bk-9"))
                .willReturn(aResponse().withStatus(503)));
        PaymentClient client = payments(FAST);
        assertThat(client.findByReference("bk-7"))
                .isEqualTo(new RemoteResult.Ok<>(java.util.Optional.of(new PaymentClient.Payment(PAYMENT_ID, "CAPTURED", null))));
        assertThat(client.findByReference("bk-8")).isEqualTo(new RemoteResult.Ok<>(java.util.Optional.empty()));
        assertThat(client.findByReference("bk-9")).isInstanceOf(RemoteResult.Unavailable.class);
    }

    // --- not sent at all ---

    @Test
    void aRefusedConnectionWasNeverExecuted() {
        ResilientHttp nowhere = new ResilientHttp("payment", "http://127.0.0.1:1", FAST, JSON, meters);
        RemoteResult<PaymentClient.Payment> r = new HttpPaymentClient(nowhere, "k").authorize("bk-6", 1, "tok_visa", "k6");
        assertThat(r).isInstanceOfSatisfying(RemoteResult.Unavailable.class, u -> assertThat(u.maybeExecuted()).isFalse());
    }

    @Test
    void aConnectionResetMidResponseMayHaveExecuted() {
        wm.stubFor(post(urlEqualTo("/payments/void-by-reference"))
                .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));
        assertThat(payments(FAST).voidByReference("bk-7", "k7"))
                .isInstanceOfSatisfying(RemoteResult.Unavailable.class, u -> assertThat(u.maybeExecuted()).isTrue());
    }

    // --- circuit breaker ---

    @Test
    void repeated5xxOpenTheBreakerWhichThenFailsFastAndRecoversThroughHalfOpen() throws Exception {
        wm.stubFor(post(urlEqualTo("/payments/" + PAYMENT_ID + "/capture")).willReturn(aResponse().withStatus(500)));
        ResilientHttp http = http("payment", FAST);
        PaymentClient client = new HttpPaymentClient(http, "k");

        RemoteResult<PaymentClient.Payment> first = client.capture(PAYMENT_ID, "c1");  // 3 attempts, 3 failures
        RemoteResult<PaymentClient.Payment> second = client.capture(PAYMENT_ID, "c2"); // 4th failure opens it
        assertThat(first).isInstanceOf(RemoteResult.Unavailable.class);
        assertThat(second).isInstanceOfSatisfying(RemoteResult.Unavailable.class, u -> {
            assertThat(u.reason()).contains("circuit open");
            assertThat(u.maybeExecuted()).as("its first attempt did reach the server").isTrue();
        });
        assertThat(http.breakerState()).isEqualTo(CircuitBreaker.State.OPEN);
        int sentBefore = wm.findAll(postRequestedFor(urlEqualTo("/payments/" + PAYMENT_ID + "/capture"))).size();
        assertThat(sentBefore).isEqualTo(4);

        RemoteResult<PaymentClient.Payment> third = client.capture(PAYMENT_ID, "c3");
        assertThat(third).isInstanceOfSatisfying(RemoteResult.Unavailable.class, u -> assertThat(u.maybeExecuted()).isFalse());
        assertThat(wm.findAll(postRequestedFor(urlEqualTo("/payments/" + PAYMENT_ID + "/capture")))).as("failed fast").hasSize(4);

        wm.stubFor(post(urlEqualTo("/payments/" + PAYMENT_ID + "/capture"))
                .willReturn(aResponse().withStatus(200).withBody(paymentJson("CAPTURED", null))));
        Thread.sleep(350); // waitDurationInOpenState
        for (int i = 0; i < 3; i++) {
            assertThat(client.capture(PAYMENT_ID, "c4-" + i)).isInstanceOf(RemoteResult.Ok.class);
        }
        assertThat(http.breakerState()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(meters.counter("booking.client.breaker.transition", "client", "payment", "to", "OPEN").count()).isEqualTo(1);
    }

    // --- bulkhead ---

    /**
     * Payment hangs; rewards is healthy. Payment's bulkhead (2 slots) turns the excess payment calls
     * away at once, and rewards calls, which have their own bulkhead, stay fast. Break-it: sharing one
     * ResilientHttp (one bulkhead) for both makes the rewards calls queue behind payment and fail.
     */
    @Test
    void aSlowPaymentGatewayDoesNotStarveRewardsCalls() throws Exception {
        ResilienceSettings slowOk = new ResilienceSettings(Duration.ofMillis(200), Duration.ofSeconds(3), 1,
                Duration.ofMillis(10), 20, 20, 50f, Duration.ofSeconds(10), 2, Duration.ofMillis(20));
        wm.stubFor(post(urlEqualTo("/payments/authorizations"))
                .willReturn(aResponse().withFixedDelay(1500).withStatus(201).withBody(paymentJson("AUTHORIZED", null))));
        wm.stubFor(post(urlEqualTo("/internal/reservations")).willReturn(aResponse().withStatus(201).withBody(reservationJson())));
        PaymentClient pay = payments(slowOk);
        RewardsClient rew = rewards(slowOk);

        int payers = 6;
        ExecutorService pool = Executors.newFixedThreadPool(payers);
        CyclicBarrier barrier = new CyclicBarrier(payers);
        List<Future<RemoteResult<PaymentClient.Payment>>> payments = new ArrayList<>();
        try {
            for (int i = 0; i < payers; i++) {
                int n = i;
                payments.add(pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    return pay.authorize("bk-b" + n, 100, "tok_visa", "kb" + n);
                }));
            }
            Thread.sleep(200); // payment's two slots are now busy for ~1.5 s
            long start = System.nanoTime();
            for (int i = 0; i < 5; i++) {
                assertThat(rew.reserve(UUID.randomUUID(), 30, "bk-r" + i, 3600, "kr" + i)).isInstanceOf(RemoteResult.Ok.class);
            }
            assertThat(Duration.ofNanos(System.nanoTime() - start)).as("rewards unaffected").isLessThan(Duration.ofMillis(1000));

            int ok = 0;
            int turnedAway = 0;
            for (Future<RemoteResult<PaymentClient.Payment>> f : payments) {
                RemoteResult<PaymentClient.Payment> r = f.get(10, TimeUnit.SECONDS);
                if (r instanceof RemoteResult.Ok) {
                    ok++;
                } else if (r instanceof RemoteResult.Unavailable<PaymentClient.Payment> u && u.reason().contains("bulkhead full")) {
                    assertThat(u.maybeExecuted()).isFalse();
                    turnedAway++;
                }
            }
            assertThat(ok).isEqualTo(2);
            assertThat(turnedAway).isEqualTo(payers - 2);
        } finally {
            pool.shutdownNow();
        }
    }

    // --- auth ---

    @Test
    void rewardsCallsCarryAValidServiceToken() {
        wm.stubFor(post(urlEqualTo("/internal/reservations/release-by-booking-ref"))
                .withRequestBody(matching(".*\"booking_ref\":\"bk-9\".*"))
                .withHeader("Idempotency-Key", equalTo("saga-9-release"))
                .willReturn(aResponse().withStatus(200).withBody("{\"booking_ref\":\"bk-9\",\"outcome\":\"NOTHING_TO_RELEASE\"}")));
        assertThat(rewards(FAST).releaseByBookingRef("bk-9", "saga-9-release"))
                .isEqualTo(new RemoteResult.Ok<>(new RewardsClient.Release("NOTHING_TO_RELEASE")));
        String bearer = wm.findAll(postRequestedFor(urlEqualTo("/internal/reservations/release-by-booking-ref")))
                .getFirst().getHeader("Authorization").substring("Bearer ".length());
        Jwt jwt = JwtSupport.decoder((RSAPublicKey) SERVICE_KEYS.getPublic(), Clock.systemUTC(), "booking-service", "rewards-service")
                .decode(bearer);
        assertThat(jwt.getClaimAsString("scope")).isEqualTo("rewards:reserve");
    }

    static ServiceTokenIssuer issuer() {
        return new ServiceTokenIssuer(
                JwtSupport.encoder((RSAPublicKey) SERVICE_KEYS.getPublic(), (RSAPrivateKey) SERVICE_KEYS.getPrivate(), "svc"),
                Clock.systemUTC(), "booking-service", "rewards-service", List.of("rewards:reserve"), Duration.ofMinutes(5));
    }

    static Set<String> keys(List<LoggedRequest> requests) {
        return requests.stream().map(r -> r.getHeader("Idempotency-Key")).collect(Collectors.toSet());
    }
}
