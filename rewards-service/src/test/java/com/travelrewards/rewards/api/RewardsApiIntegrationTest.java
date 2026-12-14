package com.travelrewards.rewards.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.travelrewards.commons.security.JwtSupport;
import com.travelrewards.commons.security.ServiceTokenIssuer;
import com.travelrewards.events.EventEnvelope;
import com.travelrewards.events.cardtxn.CardTransactionEventTypes;
import com.travelrewards.events.cardtxn.CardTransactionPayload;
import com.travelrewards.rewards.auth.JwtKeys;
import com.travelrewards.rewards.testsupport.MutableClock;
import com.travelrewards.rewards.txn.CardTransactionEventHandler;
import com.travelrewards.rewards.txn.TransitionResult;
import com.travelrewards.rewards.wallet.WalletService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * S13 over real HTTP: Spring Security chains, Postgres, Redis, the real event handler for card data.
 * Users are fresh per test, so tests do not depend on each other or on order.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "rewards.consumer.listeners-enabled=false", "spring.kafka.admin.auto-create=false", "rewards.jobs.enabled=false"})
@Testcontainers
class RewardsApiIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    static final Instant START = Instant.parse("2026-06-15T10:00:00Z");
    static final MutableClock CLOCK = new MutableClock(START);

    @TestConfiguration
    static class Config {
        @Bean
        @Primary
        Clock testClock() {
            return CLOCK;
        }
    }

    @Autowired TestRestTemplate http;
    @Autowired JwtKeys keys;
    @Autowired CardTransactionEventHandler handler;
    @Autowired WalletService wallets;
    @Autowired JdbcClient jdbc;
    final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void resetClock() {
        CLOCK.set(START);
    }

    // ------------------------------------------------------------------ user reads

    @Test
    void walletLotsStatementAndTransactionsAgreeWithEachOther() throws Exception {
        User u = newUser();
        for (int i = 0; i < 3; i++) {
            spend(u.id, "AIRLINE", "4511", 20_000);
            CLOCK.advance(Duration.ofMinutes(1));
        }

        JsonNode wallet = body(get("/api/wallet", u.token));
        long available = wallet.get("available").asLong();
        assertThat(available).isPositive();
        assertThat(wallet.get("reserved").asLong()).isZero();
        assertThat(wallet.get("total").asLong()).isEqualTo(available);
        assertThat(wallet.get("user_id").asText()).isEqualTo(u.id.toString());

        JsonNode txns = body(get("/api/transactions", u.token));
        assertThat(txns.get("items")).hasSize(3);
        assertThat(txns.has("next_cursor")).as("present even on the last page").isTrue();
        assertThat(txns.get("next_cursor").isNull()).isTrue();
        long earned = 0;
        for (JsonNode t : txns.get("items")) {
            assertThat(t.get("status").asText()).isEqualTo("CLEARED");
            assertThat(t.get("amount_paise").asLong()).isEqualTo(20_000);
            earned += t.get("coins_earned").asLong();
        }

        JsonNode statement = body(get("/api/ledger/statement", u.token));
        long delta = 0;
        for (JsonNode e : statement.get("items")) {
            assertThat(e.get("type").asText()).isEqualTo("EARN");
            delta += e.get("coins_delta").asLong();
        }

        long lotsRemaining = 0;
        for (JsonNode lot : body(get("/api/wallet/lots", u.token))) {
            lotsRemaining += lot.get("remaining").asLong();
            assertThat(lot.get("expired").asBoolean()).isFalse();
        }
        // The same coins seen four ways: wallet cache, per-transaction earn, ledger, lots (invariant 3).
        assertThat(earned).isEqualTo(available);
        assertThat(delta).isEqualTo(available);
        assertThat(lotsRemaining).isEqualTo(available);
    }

    @Test
    void aUserSeesOnlyTheirOwnData() throws Exception {
        User a = newUser();
        User b = newUser();
        spend(a.id, "AIRLINE", "4511", 20_000);

        assertThat(body(get("/api/wallet", b.token)).get("available").asLong()).isZero();
        assertThat(body(get("/api/transactions", b.token)).get("items")).isEmpty();
        assertThat(body(get("/api/ledger/statement", b.token)).get("items")).isEmpty();
        assertThat(body(get("/api/wallet/lots", b.token))).isEmpty();
        assertThat(body(get("/api/transactions", a.token)).get("items")).hasSize(1);
    }

    @Test
    void expiringSoonCountsOnlyLotsExpiringWithin30Days() throws Exception {
        User u = newUser();
        wallets.credit(u.id, 7, START.plus(Duration.ofDays(10)), "EARN", "soon-" + UUID.randomUUID());
        wallets.credit(u.id, 50, START.plus(Duration.ofDays(200)), "EARN", "later-" + UUID.randomUUID());

        JsonNode wallet = body(get("/api/wallet", u.token));
        assertThat(wallet.get("available").asLong()).isEqualTo(57);
        assertThat(wallet.get("expiring_soon_coins").asLong()).isEqualTo(7);

        JsonNode lots = body(get("/api/wallet/lots", u.token));
        assertThat(lots.get(0).get("remaining").asLong()).as("FEFO: earliest expiry first").isEqualTo(7);
        assertThat(lots.get(1).get("remaining").asLong()).isEqualTo(50);
    }

    // ------------------------------------------------------------------ pagination

    /**
     * Keyset pagination must neither repeat nor skip rows when new rows arrive between page reads
     * (offset pagination would shift and repeat). Break-it: ordering by created_at instead of the
     * entry id makes same-timestamp entries cross page boundaries unpredictably.
     */
    @Test
    void statementPagesAreStableWhileNewEntriesArrive() throws Exception {
        User u = newUser();
        for (int i = 0; i < 25; i++) {
            wallets.credit(u.id, 1, START.plus(Duration.ofDays(300)), "EARN", "seed-" + i + "-" + UUID.randomUUID());
        }
        List<Long> seen = new ArrayList<>();
        JsonNode page = body(get("/api/ledger/statement?limit=10", u.token));
        page.get("items").forEach(e -> seen.add(e.get("entry_id").asLong()));

        for (int i = 0; i < 5; i++) { // arrive after page 1 was read
            wallets.credit(u.id, 1, START.plus(Duration.ofDays(300)), "EARN", "late-" + i + "-" + UUID.randomUUID());
        }
        int pages = 1;
        while (page.hasNonNull("next_cursor")) {
            page = body(get("/api/ledger/statement?limit=10&cursor=" + page.get("next_cursor").asText(), u.token));
            page.get("items").forEach(e -> seen.add(e.get("entry_id").asLong()));
            pages++;
        }
        assertThat(pages).isEqualTo(3);
        assertThat(seen).hasSize(25).doesNotHaveDuplicates();
        assertThat(seen).isSortedAccordingTo((x, y) -> Long.compare(y, x));
        assertThat(body(get("/api/ledger/statement?limit=100", u.token)).get("items")).hasSize(30);
    }

    @Test
    void transactionPagesCoverEveryTransactionOnceEvenWithEqualTimestamps() throws Exception {
        User u = newUser();
        Set<String> expected = new HashSet<>();
        for (int i = 0; i < 7; i++) {
            expected.add(spend(u.id, "GROCERY", "5411", 10_000));
            if (i % 3 == 2) {
                CLOCK.advance(Duration.ofMinutes(1)); // three transactions share each timestamp
            }
        }
        List<String> seen = new ArrayList<>();
        List<String> times = new ArrayList<>();
        String cursor = null;
        do {
            JsonNode page = body(get("/api/transactions?limit=2" + (cursor == null ? "" : "&cursor=" + cursor), u.token));
            for (JsonNode t : page.get("items")) {
                seen.add(t.get("external_txn_id").asText());
                times.add(t.get("authorized_at").asText());
            }
            cursor = page.hasNonNull("next_cursor") ? page.get("next_cursor").asText() : null;
        } while (cursor != null);

        assertThat(seen).hasSize(7).doesNotHaveDuplicates();
        assertThat(new HashSet<>(seen)).isEqualTo(expected);
        assertThat(times).isSortedAccordingTo((x, y) -> Instant.parse(y).compareTo(Instant.parse(x)));
    }

    // ------------------------------------------------------------------ error matrix

    @Test
    void errorMatrixUsesProblemJsonWithErrorCodes() throws Exception {
        User u = newUser();
        wallets.credit(u.id, 100, START.plus(Duration.ofDays(300)), "EARN", "seed-" + UUID.randomUUID());
        String svc = serviceToken(List.of("rewards:reserve"));

        ResponseEntity<String> noToken = get("/api/wallet", null);
        assertProblem(noToken, HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        assertThat(noToken.getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE)).startsWith("Bearer");
        assertThat(noToken.getHeaders().getContentType().toString()).startsWith("application/problem+json");

        assertProblem(get("/api/wallet", "not-a-jwt"), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        assertProblem(post("/internal/reservations", reserveBody(u.id, 10, ref()), serviceToken(List.of("rewards:read")), key()),
                HttpStatus.FORBIDDEN, "FORBIDDEN");
        assertProblem(post("/internal/reservations", reserveBody(u.id, 10, ref()), u.token, key()),
                HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");

        assertProblem(post("/internal/reservations/" + UUID.randomUUID() + "/commit", null, svc, key()),
                HttpStatus.NOT_FOUND, "NOT_FOUND");
        assertProblem(post("/internal/reservations", reserveBody(UUID.randomUUID(), 10, ref()), svc, key()),
                HttpStatus.NOT_FOUND, "NOT_FOUND");
        assertProblem(post("/internal/reservations", reserveBody(u.id, 101, ref()), svc, key()),
                HttpStatus.CONFLICT, "INSUFFICIENT_BALANCE");

        ResponseEntity<String> zero = post("/internal/reservations", reserveBody(u.id, 0, ref()), svc, key());
        assertProblem(zero, HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED");
        assertThat(body(zero).get("fields").has("amount")).isTrue();

        ResponseEntity<String> badLimit = get("/api/ledger/statement?limit=0", u.token);
        assertProblem(badLimit, HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_FAILED");
        assertThat(body(badLimit).get("fields").has("limit")).isTrue();

        assertProblem(get("/api/ledger/statement?cursor=garbage", u.token), HttpStatus.BAD_REQUEST, "INVALID_CURSOR");
        String txnCursor = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString(("v1|t|" + START + "|" + UUID.randomUUID()).getBytes());
        assertProblem(get("/api/ledger/statement?cursor=" + txnCursor, u.token), HttpStatus.BAD_REQUEST, "INVALID_CURSOR");

        assertProblem(post("/internal/reservations", reserveBody(u.id, 10, ref()), svc, null),
                HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED");

        String reused = key();
        assertThat(post("/internal/reservations", reserveBody(u.id, 10, ref()), svc, reused).getStatusCode())
                .isEqualTo(HttpStatus.CREATED);
        assertProblem(post("/internal/reservations", reserveBody(u.id, 11, ref()), svc, reused),
                HttpStatus.UNPROCESSABLE_ENTITY, "IDEMPOTENCY_KEY_REUSED");
    }

    // ------------------------------------------------------------------ internal reservations

    @Test
    void releaseByBookingRefCompensatesWithoutTheReservationId() throws Exception {
        User u = newUser();
        wallets.credit(u.id, 100, START.plus(Duration.ofDays(300)), "EARN", "seed-" + UUID.randomUUID());
        String svc = serviceToken(List.of("rewards:reserve"));
        String reserved = ref();
        post("/internal/reservations", reserveBody(u.id, 30, reserved), svc, key());

        ResponseEntity<String> released = post("/internal/reservations/release-by-booking-ref",
                Map.of("booking_ref", reserved), svc, key());
        assertThat(released.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(body(released).get("outcome").asText()).isEqualTo("RELEASED");
        assertThat(body(released).at("/reservation/status").asText()).isEqualTo("RELEASED");
        assertThat(body(get("/api/wallet", u.token)).get("available").asLong()).isEqualTo(100);

        String neverReserved = ref();
        ResponseEntity<String> nothing = post("/internal/reservations/release-by-booking-ref",
                Map.of("booking_ref", neverReserved), svc, key());
        assertThat(body(nothing).get("outcome").asText()).isEqualTo("NOTHING_TO_RELEASE");
        assertThat(body(nothing).has("reservation")).as("null omitted").isFalse();
        assertProblem(post("/internal/reservations", reserveBody(u.id, 30, neverReserved), svc, key()),
                HttpStatus.CONFLICT, "BOOKING_REF_RELEASED");
    }

    @Test
    void refundByBookingRefGivesCommittedCoinsBackOnce() throws Exception {
        User u = newUser();
        wallets.credit(u.id, 100, START.plus(Duration.ofDays(300)), "EARN", "seed-" + UUID.randomUUID());
        String svc = serviceToken(List.of("rewards:reserve"));
        String ref = ref();
        String id = body(post("/internal/reservations", reserveBody(u.id, 30, ref), svc, key())).get("reservation_id").asText();
        assertProblem(post("/internal/reservations/refund-by-booking-ref", Map.of("booking_ref", ref), svc, key()),
                HttpStatus.CONFLICT, "RESERVATION_NOT_REFUNDABLE");
        assertThat(post("/internal/reservations/" + id + "/commit", null, svc, key()).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(body(get("/api/wallet", u.token)).get("available").asLong()).isEqualTo(70);

        ResponseEntity<String> refunded = post("/internal/reservations/refund-by-booking-ref", Map.of("booking_ref", ref), svc, key());
        assertThat(refunded.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(body(refunded).get("outcome").asText()).isEqualTo("REFUNDED");
        assertThat(body(refunded).at("/reservation/status").asText()).isEqualTo("REFUNDED");
        assertThat(body(post("/internal/reservations/refund-by-booking-ref", Map.of("booking_ref", ref), svc, key()))
                .get("outcome").asText()).isEqualTo("ALREADY_REFUNDED");
        assertThat(body(get("/api/wallet", u.token)).get("available").asLong()).isEqualTo(100);
        assertProblem(post("/internal/reservations/refund-by-booking-ref", Map.of("booking_ref", ref()), svc, key()),
                HttpStatus.NOT_FOUND, "RESERVATION_NOT_FOUND");
    }

    @Test
    void aRetriedReserveReplaysTheFirstAnswerAndReservesOnce() throws Exception {
        User u = newUser();
        wallets.credit(u.id, 100, START.plus(Duration.ofDays(300)), "EARN", "seed-" + UUID.randomUUID());
        String svc = serviceToken(List.of("rewards:reserve"));
        String key = key();
        Map<String, Object> req = reserveBody(u.id, 30, ref());

        ResponseEntity<String> first = post("/internal/reservations", req, svc, key);
        CLOCK.advance(Duration.ofSeconds(5)); // a replay must not compute a new expiry
        ResponseEntity<String> retry = post("/internal/reservations", req, svc, key);

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(retry.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(first.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("false");
        assertThat(retry.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
        assertThat(body(retry)).isEqualTo(body(first));
        assertThat(body(first).get("expires_at").asText()).isEqualTo(START.plusSeconds(900).toString());

        JsonNode wallet = body(get("/api/wallet", u.token));
        assertThat(wallet.get("available").asLong()).isEqualTo(70);
        assertThat(wallet.get("reserved").asLong()).isEqualTo(30);
    }

    /** Break-it: without the shared transaction in IdempotentExecutor, callers see 409 IN_PROGRESS instead of the answer. */
    @Test
    void concurrentReservesWithOneKeyCreateOneReservationAndAllGetIt() throws Exception {
        User u = newUser();
        wallets.credit(u.id, 100, START.plus(Duration.ofDays(300)), "EARN", "seed-" + UUID.randomUUID());
        String svc = serviceToken(List.of("rewards:reserve"));
        String key = key();
        Map<String, Object> req = reserveBody(u.id, 40, ref());
        int threads = 6;
        CyclicBarrier barrier = new CyclicBarrier(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<ResponseEntity<String>>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return post("/internal/reservations", req, svc, key);
                }));
            }
            Set<String> ids = new HashSet<>();
            for (Future<ResponseEntity<String>> f : futures) {
                ResponseEntity<String> r = f.get(30, TimeUnit.SECONDS);
                assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
                ids.add(body(r).get("reservation_id").asText());
            }
            assertThat(ids).hasSize(1);
        } finally {
            pool.shutdownNow();
        }
        assertThat(body(get("/api/wallet", u.token)).get("reserved").asLong()).isEqualTo(40);
        assertThat(jdbc.sql("SELECT COUNT(*)::int FROM coin_reservations WHERE user_id = :u").param("u", u.id)
                .query(Integer.class).single()).isEqualTo(1);
    }

    @Test
    void bookingRefIsANaturalKeyAcrossIdempotencyKeys() throws Exception {
        User u = newUser();
        wallets.credit(u.id, 100, START.plus(Duration.ofDays(300)), "EARN", "seed-" + UUID.randomUUID());
        String svc = serviceToken(List.of("rewards:reserve"));
        String bookingRef = ref();

        JsonNode first = body(post("/internal/reservations", reserveBody(u.id, 25, bookingRef), svc, key()));
        JsonNode again = body(post("/internal/reservations", reserveBody(u.id, 25, bookingRef), svc, key()));
        assertThat(again.get("reservation_id")).isEqualTo(first.get("reservation_id"));
        assertProblem(post("/internal/reservations", reserveBody(u.id, 26, bookingRef), svc, key()),
                HttpStatus.CONFLICT, "BOOKING_REF_CONFLICT");
        assertThat(body(get("/api/wallet", u.token)).get("reserved").asLong()).isEqualTo(25);
    }

    @Test
    void commitAndReleaseFollowTheTccRules() throws Exception {
        User u = newUser();
        wallets.credit(u.id, 100, START.plus(Duration.ofDays(300)), "EARN", "seed-" + UUID.randomUUID());
        String svc = serviceToken(List.of("rewards:reserve"));

        String toCommit = body(post("/internal/reservations", reserveBody(u.id, 30, ref()), svc, key()))
                .get("reservation_id").asText();
        ResponseEntity<String> committed = post("/internal/reservations/" + toCommit + "/commit", null, svc, key());
        assertThat(committed.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(body(committed).get("status").asText()).isEqualTo("COMMITTED");
        ResponseEntity<String> commitAgain = post("/internal/reservations/" + toCommit + "/commit", null, svc, key());
        assertThat(body(commitAgain).get("status").asText()).as("commit is idempotent by state too").isEqualTo("COMMITTED");
        assertProblem(post("/internal/reservations/" + toCommit + "/release", null, svc, key()),
                HttpStatus.CONFLICT, "RESERVATION_NOT_RELEASABLE");

        String toRelease = body(post("/internal/reservations", reserveBody(u.id, 20, ref()), svc, key()))
                .get("reservation_id").asText();
        assertThat(body(post("/internal/reservations/" + toRelease + "/release", null, svc, key())).get("status").asText())
                .isEqualTo("RELEASED");
        assertThat(body(get("/internal/reservations/" + toRelease, svc)).get("status").asText()).isEqualTo("RELEASED");
        assertProblem(post("/internal/reservations/" + toRelease + "/commit", null, svc, key()),
                HttpStatus.CONFLICT, "RESERVATION_NOT_COMMITTABLE");

        JsonNode wallet = body(get("/api/wallet", u.token));
        assertThat(wallet.get("available").asLong()).isEqualTo(70);
        assertThat(wallet.get("reserved").asLong()).isZero();
        JsonNode newest = body(get("/api/ledger/statement?limit=1", u.token)).get("items").get(0);
        assertThat(newest.get("type").asText()).isEqualTo("REDEEM");
        assertThat(newest.get("coins_delta").asLong()).isEqualTo(-30);
    }

    @Test
    void commitAfterTheTtlIs409Expired() throws Exception {
        User u = newUser();
        wallets.credit(u.id, 100, START.plus(Duration.ofDays(300)), "EARN", "seed-" + UUID.randomUUID());
        String svc = serviceToken(List.of("rewards:reserve"));
        Map<String, Object> req = new java.util.HashMap<>(reserveBody(u.id, 10, ref()));
        req.put("ttl_seconds", 60);
        String id = body(post("/internal/reservations", req, svc, key())).get("reservation_id").asText();
        CLOCK.advance(Duration.ofSeconds(61));
        assertProblem(post("/internal/reservations/" + id + "/commit", null, svc, key()),
                HttpStatus.CONFLICT, "RESERVATION_EXPIRED");
    }

    @Test
    void openApiDocumentDescribesTheApiAndIsPublic() throws Exception {
        ResponseEntity<String> docs = get("/v3/api-docs", null);
        assertThat(docs.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode paths = body(docs).get("paths");
        assertThat(paths.has("/api/wallet")).isTrue();
        assertThat(paths.has("/api/ledger/statement")).isTrue();
        assertThat(paths.has("/internal/reservations")).isTrue();
        assertThat(paths.has("/internal/reservations/{id}/commit")).isTrue();
        assertThat(body(docs).get("components").get("securitySchemes").has("service-jwt")).isTrue();
    }

    // ------------------------------------------------------------------ helpers

    record User(UUID id, String token) {}

    User newUser() throws Exception {
        String email = "api-" + UUID.randomUUID() + "@example.test";
        ResponseEntity<String> reg = post("/api/auth/register", Map.of("email", email, "password", "correct horse battery"), null, null);
        assertThat(reg.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        JsonNode login = body(post("/api/auth/login", Map.of("email", email, "password", "correct horse battery"), null, null));
        return new User(UUID.fromString(login.get("user_id").asText()), login.get("access_token").asText());
    }

    /** AUTHORIZED then CLEARED through the real handler; returns the external transaction id. */
    String spend(UUID userId, String category, String mcc, long paise) {
        CardTransactionPayload p = new CardTransactionPayload("ext-" + UUID.randomUUID(), UUID.randomUUID(), userId,
                "Test Merchant", mcc, category, paise, "INR");
        assertThat(handler.handle(env(CardTransactionEventTypes.AUTHORIZED, p)).result()).isEqualTo(TransitionResult.APPLIED);
        assertThat(handler.handle(env(CardTransactionEventTypes.CLEARED, p)).result()).isEqualTo(TransitionResult.APPLIED);
        return p.externalTxnId();
    }

    static EventEnvelope<CardTransactionPayload> env(String type, CardTransactionPayload p) {
        return new EventEnvelope<>(UUID.randomUUID(), type, 1, CLOCK.instant(), "card_transaction", p.cardId().toString(),
                null, null, "spend-simulator", p);
    }

    String serviceToken(List<String> scopes) {
        return new ServiceTokenIssuer(JwtSupport.encoder(keys.servicePublic(), keys.servicePrivateForTestsOnly(), "svc-1"),
                CLOCK, "booking-service", "rewards-service", scopes, Duration.ofMinutes(5)).token();
    }

    static Map<String, Object> reserveBody(UUID userId, long amount, String bookingRef) {
        return Map.of("user_id", userId.toString(), "amount", amount, "booking_ref", bookingRef);
    }

    static String ref() {
        return "bk-" + UUID.randomUUID();
    }

    static String key() {
        return UUID.randomUUID().toString();
    }

    void assertProblem(ResponseEntity<String> r, HttpStatus status, String code) throws Exception {
        assertThat(r.getStatusCode()).as(r.getBody()).isEqualTo(status);
        assertThat(body(r).get("error_code").asText()).as(r.getBody()).isEqualTo(code);
        assertThat(body(r).get("status").asInt()).isEqualTo(status.value());
    }

    ResponseEntity<String> post(String path, Object body, String token, String idempotencyKey) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) {
            headers.setBearerAuth(token);
        }
        if (idempotencyKey != null) {
            headers.set("Idempotency-Key", idempotencyKey);
        }
        return http.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }

    ResponseEntity<String> get(String path, String token) {
        HttpHeaders headers = new HttpHeaders();
        if (token != null) {
            headers.setBearerAuth(token);
        }
        return http.exchange(java.net.URI.create(http.getRootUri() + path), HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }

    JsonNode body(ResponseEntity<String> response) throws Exception {
        return json.readTree(response.getBody());
    }
}
