package com.travelrewards.booking.bookings;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.travelrewards.booking.auth.UserTokenKeys;
import com.travelrewards.booking.flights.FlightSeeder;
import com.travelrewards.booking.rewards.RewardsWalletClient;
import com.travelrewards.booking.testsupport.MutableClock;
import com.travelrewards.commons.error.UnauthorizedException;
import com.travelrewards.commons.security.AccessTokenDenylist;
import com.travelrewards.commons.security.JwtSupport;
import org.springframework.data.redis.core.StringRedisTemplate;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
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
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * POST/GET /api/bookings over HTTP: real Postgres and Redis, real RS256 user tokens (signed with the
 * ephemeral test key pair). Only the rewards wallet call is faked: its HTTP client has its own test.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "booking.seed.enabled=false")
@Testcontainers
class BookingApiIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    static final Instant NOW = Instant.parse("2026-06-13T00:30:00Z");
    static final MutableClock CLOCK = new MutableClock(NOW);
    /** What the fake rewards wallet answers for a token's user; default: plenty of coins. */
    static final AtomicReference<Function<String, OptionalLong>> WALLET = new AtomicReference<>();
    static final AtomicInteger WALLET_CALLS = new AtomicInteger();

    @TestConfiguration
    static class Config {
        @Bean @Primary Clock testClock() { return CLOCK; }

        @Bean @Primary RewardsWalletClient fakeWallet() {
            return token -> {
                WALLET_CALLS.incrementAndGet();
                return WALLET.get().apply(token);
            };
        }
    }

    @Autowired TestRestTemplate http;
    @Autowired FlightSeeder seeder;
    @Autowired JdbcClient jdbc;
    @Autowired UserTokenKeys keys;
    @Autowired StringRedisTemplate redisTemplate;
    final ObjectMapper json = new ObjectMapper();
    static boolean seeded;
    JwtEncoder encoder;

    @BeforeEach
    void setUp() {
        CLOCK.set(NOW);
        if (!seeded) {
            seeder.seed(LocalDate.of(2026, 6, 13), 10);
            seeded = true;
        }
        encoder = JwtSupport.encoder(keys.publicKey(), keys.privateKeyForTestsOnly(), "test");
        WALLET.set(token -> OptionalLong.of(1_000_000));
        WALLET_CALLS.set(0);
    }

    // --- happy path and the one-transaction write ---

    @Test
    void cancelAcceptsAConfirmedBookingOnceAndRefusesTheRest() throws Exception {
        UUID user = UUID.randomUUID();
        String id = json.readTree(create(user, key(), body(fare(0).id, 1, 0, "tok_visa")).getBody()).get("id").asText();
        assertProblem(cancel(user, id), 409, "BOOKING_NOT_CANCELLABLE"); // still PENDING
        // as if the saga had finished
        jdbc.sql("UPDATE bookings SET status = 'CONFIRMED' WHERE id = :id").param("id", UUID.fromString(id)).update();
        jdbc.sql("UPDATE saga_instances SET state = 'CONFIRMED' WHERE booking_id = :id").param("id", UUID.fromString(id)).update();

        assertProblem(cancel(UUID.randomUUID(), id), 404, "BOOKING_NOT_FOUND");
        ResponseEntity<String> r = cancel(user, id);
        assertThat(r.getStatusCode().value()).isEqualTo(202);
        JsonNode b = json.readTree(r.getBody());
        assertThat(b.get("status").asText()).isEqualTo("CANCELLING");
        assertThat(b.at("/saga/state").asText()).isEqualTo("CANCELLING_PAYMENT");
        ResponseEntity<String> again = cancel(user, id);
        assertThat(again.getStatusCode().value()).isEqualTo(202);
        assertThat(json.readTree(again.getBody()).get("status").asText()).isEqualTo("CANCELLING");
    }

    @Test
    void aTokenRevokedByLogoutAtRewardsIsRefusedHereToo() {
        UUID user = UUID.randomUUID();
        String jti = UUID.randomUUID().toString();
        String revoked = token(user, jti);
        // what rewards' logout does: list the jti in the shared Redis until the token would expire
        new AccessTokenDenylist(redisTemplate, CLOCK).deny(jti, CLOCK.instant().plus(Duration.ofMinutes(15)));

        assertThat(listWith(revoked).getStatusCode().value()).isEqualTo(401);
        assertThat(listWith(token(user, UUID.randomUUID().toString())).getStatusCode().value())
                .as("another token of the same user is unaffected").isEqualTo(200);
    }

    @Test
    void createReturns202AndWritesBookingPassengersAndSagaTogether() throws Exception {
        UUID user = UUID.randomUUID();
        Fare fare = fare(0);
        ResponseEntity<String> r = create(user, key(), body(fare.id, 2, 500, "tok_visa"));

        assertThat(r.getStatusCode().value()).isEqualTo(202);
        assertThat(r.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("false");
        JsonNode b = json.readTree(r.getBody());
        String id = b.get("id").asText();
        assertThat(r.getHeaders().getLocation()).hasToString("/api/bookings/" + id);
        assertThat(b.get("status").asText()).isEqualTo("PENDING");
        assertThat(b.get("passenger_count").asInt()).isEqualTo(2);
        long total = fare.pricePaise * 2;
        assertThat(b.get("total_paise").asLong()).isEqualTo(total);
        assertThat(b.get("coins_used").asLong()).isEqualTo(500);
        assertThat(b.get("cash_paise").asLong()).isEqualTo(total - 500 * 100);
        assertThat(b.at("/flight/flight_no").asText()).startsWith("TR");
        assertThat(b.at("/passengers/0/first_name").asText()).isEqualTo("Asha");
        assertThat(b.at("/passengers/1/first_name").asText()).isEqualTo("Ravi");
        assertThat(b.at("/saga/state").asText()).isEqualTo("STARTED");
        assertThat(b.get("timeline")).isEmpty();

        assertThat(count("SELECT COUNT(*)::int FROM passengers WHERE booking_id = :id", id)).isEqualTo(2);
        String context = jdbc.sql("SELECT context::text FROM saga_instances WHERE booking_id = :id")
                .param("id", UUID.fromString(id)).query(String.class).single();
        JsonNode ctx = json.readTree(context);
        assertThat(ctx.get("coins").asLong()).isEqualTo(500);
        assertThat(ctx.get("card_token").asText()).isEqualTo("tok_visa");
        assertThat(ctx.get("user_id").asText()).isEqualTo(user.toString());
        assertThat(seatsAvailable(fare.id)).as("seats are the saga's job, not the API's").isEqualTo(fare.seats);
    }

    @Test
    void ifTheSagaRowCannotBeWrittenNothingIsWrittenAndTheKeyStaysUsable() throws Exception {
        UUID user = UUID.randomUUID();
        String key = key();
        Map<String, Object> body = body(fare(0).id, 1, 0, "tok_visa");
        jdbc.sql("""
                CREATE FUNCTION fail_saga() RETURNS trigger AS $$ BEGIN RAISE EXCEPTION 'injected'; END $$ LANGUAGE plpgsql;
                CREATE TRIGGER fail_saga BEFORE INSERT ON saga_instances FOR EACH ROW EXECUTE FUNCTION fail_saga();
                """).update();
        try {
            assertThat(create(user, key, body).getStatusCode().value()).isEqualTo(500);
        } finally {
            jdbc.sql("DROP TRIGGER fail_saga ON saga_instances; DROP FUNCTION fail_saga();").update();
        }
        assertThat(userBookings(user)).as("the booking insert rolled back with the saga insert").isZero();
        assertThat(jdbc.sql("SELECT COUNT(*)::int FROM passengers p JOIN bookings b ON b.id = p.booking_id WHERE b.user_id = :u")
                .param("u", user).query(Integer.class).single()).isZero();
        ResponseEntity<String> retry = create(user, key, body);
        assertThat(retry.getStatusCode().value()).isEqualTo(202);
        assertThat(retry.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("false");
        assertThat(userBookings(user)).isEqualTo(1);
    }

    // --- idempotency ---

    @Test
    void theSameKeyTwiceReturnsTheSameBookingAndSkipsTheCoinCheckOnReplay() throws Exception {
        UUID user = UUID.randomUUID();
        String key = key();
        Map<String, Object> body = body(fare(0).id, 1, 100, "tok_visa");
        ResponseEntity<String> first = create(user, key, body);
        WALLET.set(token -> OptionalLong.of(0)); // coins spent elsewhere since: the replay must not care
        ResponseEntity<String> second = create(user, key, body);

        assertThat(second.getStatusCode().value()).isEqualTo(202);
        assertThat(second.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
        // stored as JSONB: same JSON value, key order and spacing may differ
        assertThat(json.readTree(second.getBody())).isEqualTo(json.readTree(first.getBody()));
        assertThat(second.getHeaders().getLocation()).isEqualTo(first.getHeaders().getLocation());
        assertThat(userBookings(user)).isEqualTo(1);
        assertThat(WALLET_CALLS.get()).as("pre-check ran once, for the first request only").isEqualTo(1);
    }

    /** After retention purges the key's row, a late retry gets a clear 409, never a second booking or a 500. */
    @Test
    void aRetryAfterTheKeyWasPurgedIs409AndCreatesNoSecondBooking() {
        UUID user = UUID.randomUUID();
        String key = key();
        Map<String, Object> body = body(fare(0).id, 1, 0, "tok_visa");
        assertThat(create(user, key, body).getStatusCode().value()).isEqualTo(202);
        jdbc.sql("DELETE FROM idempotency_keys WHERE idem_key = :k").param("k", key).update();

        assertProblem(create(user, key, body), 409, "IDEMPOTENCY_KEY_EXPIRED");
        assertThat(userBookings(user)).isEqualTo(1);
        assertThat(create(user, key(), body).getStatusCode().value()).as("a new key works").isEqualTo(202);
    }

    @Test
    void theSameKeyWithADifferentPayloadIs422() {
        UUID user = UUID.randomUUID();
        String key = key();
        UUID bucket = fare(0).id;
        create(user, key, body(bucket, 1, 0, "tok_visa"));
        ResponseEntity<String> other = create(user, key, body(bucket, 2, 0, "tok_visa"));
        assertProblem(other, 422, "IDEMPOTENCY_KEY_REUSED");
        assertThat(userBookings(user)).isEqualTo(1);
    }

    @Test
    void keysAreScopedPerUser() {
        String key = key();
        UUID bucket = fare(0).id;
        assertThat(create(UUID.randomUUID(), key, body(bucket, 1, 0, "tok_visa")).getStatusCode().value()).isEqualTo(202);
        ResponseEntity<String> other = create(UUID.randomUUID(), key, body(bucket, 1, 0, "tok_visa"));
        assertThat(other.getStatusCode().value()).isEqualTo(202);
        assertThat(other.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("false");
    }

    /**
     * Break-it: calling BookingService.create directly instead of through the executor lets several
     * requests through; the UNIQUE (user_id, idempotency_key) backstop turns the losers into 500s,
     * so "all 202 with one id" fails.
     */
    @Test
    void concurrentRequestsWithTheSameKeyCreateOneBooking() throws Exception {
        int threads = 8;
        UUID user = UUID.randomUUID();
        String key = key();
        Map<String, Object> body = body(fare(0).id, 1, 0, "tok_visa");
        CyclicBarrier barrier = new CyclicBarrier(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<ResponseEntity<String>> responses = new ArrayList<>();
        try {
            List<Future<ResponseEntity<String>>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return create(user, key, body);
                }));
            }
            for (Future<ResponseEntity<String>> f : futures) {
                responses.add(f.get(30, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }
        Set<String> ids = new HashSet<>();
        int fresh = 0;
        for (ResponseEntity<String> r : responses) {
            assertThat(r.getStatusCode().value()).as(r.getBody()).isEqualTo(202);
            ids.add(json.readTree(r.getBody()).get("id").asText());
            if ("false".equals(r.getHeaders().getFirst("Idempotent-Replayed"))) {
                fresh++;
            }
        }
        assertThat(ids).hasSize(1);
        assertThat(fresh).isEqualTo(1);
        assertThat(userBookings(user)).isEqualTo(1);
    }

    @Test
    void aMissingOrMalformedKeyIs400() {
        UUID user = UUID.randomUUID();
        Map<String, Object> body = body(fare(0).id, 1, 0, "tok_visa");
        assertProblem(create(user, null, body), 400, "IDEMPOTENCY_KEY_REQUIRED");
        assertProblem(create(user, "has space", body), 400, "IDEMPOTENCY_KEY_INVALID");
    }

    // --- coins, price and fare rules ---

    @Test
    void moreCoinsThanTheWalletHoldsIsRejectedEarlyAndTheKeyCanBeRetried() {
        UUID user = UUID.randomUUID();
        String key = key();
        Map<String, Object> body = body(fare(0).id, 1, 300, "tok_visa");
        WALLET.set(token -> OptionalLong.of(299));
        ResponseEntity<String> r = create(user, key, body);
        assertProblem(r, 409, "INSUFFICIENT_COINS");
        assertThat(r.getBody()).contains("299").contains("300");
        assertThat(userBookings(user)).isZero();

        WALLET.set(token -> OptionalLong.of(300)); // earned some more: a failure was not stored
        assertThat(create(user, key, body).getStatusCode().value()).isEqualTo(202);
    }

    @Test
    void whenRewardsCannotAnswerTheBookingIsAcceptedAndTheSagaDecides() {
        UUID user = UUID.randomUUID();
        WALLET.set(token -> OptionalLong.empty());
        assertThat(create(user, key(), body(fare(0).id, 1, 300, "tok_visa")).getStatusCode().value()).isEqualTo(202);
    }

    @Test
    void aTokenRewardsRejectsIsRejectedHereToo() {
        WALLET.set(token -> { throw new UnauthorizedException("UNAUTHENTICATED", "Authentication required"); });
        assertProblem(create(UUID.randomUUID(), key(), body(fare(0).id, 1, 300, "tok_visa")), 401, "UNAUTHENTICATED");
    }

    @Test
    void anAllCoinsBookingNeedsNoCardAndACashOneDoes() throws Exception {
        Fare fare = fare(0);
        long allCoins = fare.pricePaise / 100;
        ResponseEntity<String> coinsOnly = create(UUID.randomUUID(), key(), body(fare.id, 1, allCoins, null));
        assertThat(coinsOnly.getStatusCode().value()).isEqualTo(202);
        assertThat(json.readTree(coinsOnly.getBody()).get("cash_paise").asLong()).isZero();

        assertProblem(create(UUID.randomUUID(), key(), body(fare.id, 1, 0, null)), 422, "CARD_TOKEN_REQUIRED");
        assertProblem(create(UUID.randomUUID(), key(), body(fare.id, 1, 0, "4111 1111 1111 1111")), 422, "PAN_NOT_ACCEPTED");
        assertProblem(create(UUID.randomUUID(), key(), body(fare.id, 1, 0, "visa")), 422, "INVALID_CARD_TOKEN");
        assertProblem(create(UUID.randomUUID(), key(), body(fare.id, 1, allCoins + 1, "tok_visa")), 422, "COINS_EXCEED_FARE");
    }

    @Test
    void fareRulesAndValidation() {
        UUID user = UUID.randomUUID();
        assertProblem(create(user, key(), body(UUID.randomUUID(), 1, 0, "tok_visa")), 404, "FARE_NOT_FOUND");

        Fare fare = fare(0);
        CLOCK.set(fare.departureAt);
        assertProblem(create(user, key(), body(fare.id, 1, 0, "tok_visa")), 422, "FLIGHT_DEPARTED");
        CLOCK.set(NOW);

        jdbc.sql("UPDATE fare_buckets SET seats_available = 1 WHERE id = :id").param("id", fare(1).id).update();
        assertProblem(create(user, key(), body(fare(1).id, 2, 0, "tok_visa")), 409, "SOLD_OUT");

        Map<String, Object> noPassengers = body(fare.id, 1, 0, "tok_visa");
        noPassengers.put("passengers", List.of());
        assertProblem(create(user, key(), noPassengers), 422, "VALIDATION_FAILED");
        Map<String, Object> badPassenger = body(fare.id, 1, 0, "tok_visa");
        badPassenger.put("passengers", List.of(Map.of("first_name", "<script>", "last_name", "X",
                "dob", "2999-01-01", "gender", "Q")));
        ResponseEntity<String> r = create(user, key(), badPassenger);
        assertProblem(r, 422, "VALIDATION_FAILED");
        assertThat(r.getBody()).contains("first_name").contains("dob").contains("gender");
        assertProblem(create(user, key(), body(fare.id, 10, 0, "tok_visa")), 422, "VALIDATION_FAILED");
        Map<String, Object> negative = body(fare.id, 1, -1, "tok_visa");
        assertProblem(create(user, key(), negative), 422, "VALIDATION_FAILED");
        assertThat(userBookings(user)).isZero();
    }

    // --- reads: owner-only, timeline, pagination ---

    @Test
    void onlyTheOwnerCanSeeABookingAndTheTimelineComesFromTheStepLog() throws Exception {
        UUID owner = UUID.randomUUID();
        String id = json.readTree(create(owner, key(), body(fare(0).id, 1, 0, "tok_visa")).getBody()).get("id").asText();
        jdbc.sql("""
                INSERT INTO saga_step_log (saga_id, step, direction, outcome, detail, at)
                SELECT id, 'HOLD_INVENTORY', 'FORWARD', 'SUCCEEDED', 'hold ok', :at FROM saga_instances WHERE booking_id = :b""")
                .param("b", UUID.fromString(id)).param("at", java.sql.Timestamp.from(NOW)).update();

        ResponseEntity<String> mine = get(owner, "/api/bookings/" + id);
        assertThat(mine.getStatusCode().value()).isEqualTo(200);
        JsonNode timeline = json.readTree(mine.getBody()).get("timeline");
        assertThat(timeline).hasSize(1);
        assertThat(timeline.get(0).get("step").asText()).isEqualTo("HOLD_INVENTORY");
        assertThat(timeline.get(0).get("outcome").asText()).isEqualTo("SUCCEEDED");

        assertProblem(get(UUID.randomUUID(), "/api/bookings/" + id), 404, "BOOKING_NOT_FOUND");
        assertThat(get(UUID.randomUUID(), "/api/bookings").getBody()).doesNotContain(id);
        assertThat(http.getForEntity("/api/bookings/" + id, String.class).getStatusCode().value()).isEqualTo(401);
    }

    @Test
    void historyIsNewestFirstWithAKeysetCursor() throws Exception {
        UUID user = UUID.randomUUID();
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            CLOCK.advance(Duration.ofSeconds(1));
            ids.add(json.readTree(create(user, key(), body(fare(0).id, 1, 0, "tok_visa")).getBody()).get("id").asText());
        }
        JsonNode page1 = json.readTree(get(user, "/api/bookings?limit=2").getBody());
        assertThat(page1.get("items")).hasSize(2);
        assertThat(page1.at("/items/0/id").asText()).isEqualTo(ids.get(2));
        assertThat(page1.at("/items/1/id").asText()).isEqualTo(ids.get(1));
        String cursor = page1.get("next_cursor").asText();
        JsonNode page2 = json.readTree(get(user, "/api/bookings?limit=2&cursor=" + cursor).getBody());
        assertThat(page2.get("items")).hasSize(1);
        assertThat(page2.at("/items/0/id").asText()).isEqualTo(ids.get(0));
        assertThat(page2.get("next_cursor").isNull()).isTrue();

        assertProblem(get(user, "/api/bookings?cursor=bm9wZQ"), 400, "INVALID_CURSOR");
        assertProblem(get(user, "/api/bookings?limit=101"), 400, "INVALID_LIMIT");
    }

    @Test
    void searchStaysPublicAndBookingsNeedAUserToken() {
        assertThat(http.getForEntity("/api/flights/search?origin=DEL&destination=BOM&date=2026-06-15", String.class)
                .getStatusCode().value()).isEqualTo(200);
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth("not-a-jwt");
        assertProblem(http.exchange("/api/bookings", HttpMethod.GET, new HttpEntity<>(h), String.class), 401, "UNAUTHENTICATED");
    }

    // --- helpers ---

    record Fare(UUID id, long pricePaise, int seats, Instant departureAt) {}

    /** The n-th ECONOMY Q fare on Monday 2026-06-15 (always after NOW). */
    Fare fare(int n) {
        return jdbc.sql("""
                SELECT fb.id, fb.price_paise, fb.seats_available, fi.departure_at
                FROM fare_buckets fb JOIN flight_instances fi ON fi.id = fb.flight_instance_id
                WHERE fb.fare_class = 'Q' AND fi.departure_at >= '2026-06-14T18:30:00Z' AND fi.departure_at < '2026-06-15T18:30:00Z'
                ORDER BY fi.departure_at, fb.id OFFSET :n LIMIT 1""")
                .param("n", n)
                .query((rs, i) -> new Fare((UUID) rs.getObject("id"), rs.getLong("price_paise"),
                        rs.getInt("seats_available"), rs.getTimestamp("departure_at").toInstant()))
                .single();
    }

    static String key() {
        return UUID.randomUUID().toString();
    }

    static Map<String, Object> body(UUID bucket, int passengers, long coins, String cardToken) {
        List<Map<String, Object>> pax = new ArrayList<>();
        String[] names = {"Asha", "Ravi", "Meera", "Kabir", "Isha", "Dev", "Tara", "Arjun", "Nila", "Veer"};
        for (int i = 0; i < passengers; i++) {
            pax.add(Map.of("first_name", names[i], "last_name", "Rao", "dob", "1990-01-0" + (i % 9 + 1), "gender", "F"));
        }
        Map<String, Object> body = new java.util.HashMap<>();
        body.put("fare_bucket_id", bucket.toString());
        body.put("passengers", pax);
        body.put("coins_to_use", coins);
        if (cardToken != null) {
            body.put("card_token", cardToken);
        }
        return body;
    }

    String token(UUID user) {
        return token(user, UUID.randomUUID().toString());
    }

    String token(UUID user, String jti) {
        Instant now = CLOCK.instant();
        JwtClaimsSet claims = JwtClaimsSet.builder().id(jti).issuer("travel-rewards").subject(user.toString())
                .audience(List.of("travel-rewards-api")).issuedAt(now).expiresAt(now.plus(Duration.ofMinutes(15)))
                .claim("scope", "user").build();
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(SignatureAlgorithm.RS256).build(), claims))
                .getTokenValue();
    }

    ResponseEntity<String> create(UUID user, String key, Map<String, Object> body) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(token(user));
        h.setContentType(MediaType.APPLICATION_JSON);
        if (key != null) {
            h.set("Idempotency-Key", key);
        }
        return http.exchange("/api/bookings", HttpMethod.POST, new HttpEntity<>(body, h), String.class);
    }

    ResponseEntity<String> cancel(UUID user, String bookingId) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(token(user));
        return http.exchange("/api/bookings/" + bookingId + "/cancel", HttpMethod.POST, new HttpEntity<>(h), String.class);
    }

    ResponseEntity<String> listWith(String bearer) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(bearer);
        return http.exchange("/api/bookings", HttpMethod.GET, new HttpEntity<>(h), String.class);
    }

    ResponseEntity<String> get(UUID user, String path) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(token(user));
        return http.exchange(path, HttpMethod.GET, new HttpEntity<>(h), String.class);
    }

    void assertProblem(ResponseEntity<String> r, int status, String code) {
        assertThat(r.getStatusCode().value()).as(r.getBody()).isEqualTo(status);
        assertThat(r.getBody()).contains("\"error_code\":\"" + code + "\"");
    }

    int userBookings(UUID user) {
        return jdbc.sql("SELECT COUNT(*)::int FROM bookings WHERE user_id = :u").param("u", user).query(Integer.class).single();
    }

    int count(String sql, String id) {
        return jdbc.sql(sql).param("id", UUID.fromString(id)).query(Integer.class).single();
    }

    int seatsAvailable(UUID bucket) {
        return jdbc.sql("SELECT seats_available FROM fare_buckets WHERE id = :id").param("id", bucket).query(Integer.class).single();
    }
}
