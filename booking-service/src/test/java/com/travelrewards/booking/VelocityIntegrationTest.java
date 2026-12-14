package com.travelrewards.booking;

import static org.assertj.core.api.Assertions.assertThat;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.travelrewards.booking.auth.UserTokenKeys;
import com.travelrewards.booking.flights.FlightSeeder;
import com.travelrewards.booking.rewards.RewardsWalletClient;
import com.travelrewards.booking.testsupport.MutableClock;
import com.travelrewards.commons.security.JwtSupport;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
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
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * S27: the velocity rules on POST /api/bookings over real HTTP and Redis: at most 3 distinct cards and
 * Rs 15,000 of card payments per user per 24 h. The last test stops Redis (fail open), so it runs last.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "booking.seed.enabled=false", "booking.velocity.enabled=true",
        "booking.velocity.max-distinct-cards=3", "booking.velocity.max-cash-paise=1500000", "booking.velocity.window=24h"})
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@Testcontainers
class VelocityIntegrationTest {

    static final long CAP = 1_500_000;

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    static final MutableClock CLOCK = new MutableClock(Instant.parse("2026-06-13T00:30:00Z"));

    @TestConfiguration
    static class Config {
        @Bean @Primary Clock testClock() { return CLOCK; }
        @Bean @Primary RewardsWalletClient fakeWallet() { return token -> OptionalLong.of(1_000_000); }
    }

    @Autowired TestRestTemplate http;
    @Autowired FlightSeeder seeder;
    @Autowired JdbcClient jdbc;
    @Autowired UserTokenKeys keys;
    final ObjectMapper json = new ObjectMapper();
    static UUID fare;
    static long price;

    @BeforeEach
    void seedOnce() {
        if (fare == null) {
            seeder.seed(LocalDate.of(2026, 6, 13), 4);
            // the latest departure, so advancing the clock by a day never makes it a departed flight
            Map<String, Object> row = jdbc.sql("""
                    SELECT fb.id, fb.price_paise FROM fare_buckets fb JOIN flight_instances fi ON fi.id = fb.flight_instance_id
                    WHERE fb.fare_class = 'Q' ORDER BY fi.departure_at DESC, fb.id LIMIT 1""").query().singleRow();
            fare = (UUID) row.get("id");
            price = ((Number) row.get("price_paise")).longValue();
            assertThat(price).as("the test needs at least 2 one-seat bookings to fit under the cap").isLessThanOrEqualTo(CAP / 2);
        }
    }

    @Test
    @Order(1)
    void aFourthDifferentCardInADayIs429AndReusingAKnownCardIsFine() throws Exception {
        UUID alice = UUID.randomUUID();
        long coins = price / 100 - 1; // 100 paise on the card each time, far below the cash cap
        for (String card : List.of("tok_a", "tok_b", "tok_c")) {
            assertThat(create(alice, 1, coins, card, UUID.randomUUID().toString()).getStatusCode().value()).isEqualTo(202);
        }
        ResponseEntity<String> fourth = create(alice, 1, coins, "tok_d", UUID.randomUUID().toString());
        assertThat(fourth.getStatusCode().value()).isEqualTo(429);
        assertThat(json.readTree(fourth.getBody()).path("error_code").asText()).isEqualTo("VELOCITY_TOO_MANY_CARDS");
        assertThat(fourth.getHeaders().getFirst("Retry-After")).isEqualTo("86400");

        assertThat(create(alice, 1, coins, "tok_b", UUID.randomUUID().toString()).getStatusCode().value())
                .as("a card already used today").isEqualTo(202);
        assertThat(create(UUID.randomUUID(), 1, coins, "tok_d", UUID.randomUUID().toString()).getStatusCode().value())
                .as("another user has their own window").isEqualTo(202);
    }

    @Test
    @Order(2)
    void cardPaymentsAreCappedPerDayAndTheWindowSlides() throws Exception {
        UUID bob = UUID.randomUUID();
        long fits = CAP / price;
        List<String> keys = new ArrayList<>();
        for (int i = 0; i < fits; i++) {
            String key = UUID.randomUUID().toString();
            keys.add(key);
            assertThat(create(bob, 1, 0, "tok_visa", key).getStatusCode().value()).as("booking %d of %d", i + 1, fits).isEqualTo(202);
        }
        ResponseEntity<String> over = create(bob, 1, 0, "tok_visa", UUID.randomUUID().toString());
        assertThat(over.getStatusCode().value()).isEqualTo(429);
        assertThat(json.readTree(over.getBody()).path("error_code").asText()).isEqualTo("VELOCITY_CASH_LIMIT");
        assertThat(over.getHeaders().getFirst("Retry-After")).isEqualTo("86400");

        ResponseEntity<String> replay = create(bob, 1, 0, "tok_visa", keys.getFirst());
        assertThat(replay.getStatusCode().value()).as("a retry of an accepted booking is replayed, not limited").isEqualTo(202);
        assertThat(replay.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");

        CLOCK.advance(Duration.ofHours(24));
        assertThat(create(bob, 1, 0, "tok_visa", UUID.randomUUID().toString()).getStatusCode().value())
                .as("yesterday's payments have left the window").isEqualTo(202);
    }

    @Test
    @Order(3)
    void oneBookingAboveTheWholeCapIs422NotARetryLater() throws Exception {
        int passengers = (int) (CAP / price) + 1;
        assertThat(passengers).as("fits in one request").isLessThanOrEqualTo(9);
        ResponseEntity<String> r = create(UUID.randomUUID(), passengers, 0, "tok_visa", UUID.randomUUID().toString());
        assertThat(r.getStatusCode().value()).isEqualTo(422);
        assertThat(json.readTree(r.getBody()).path("error_code").asText()).isEqualTo("VELOCITY_CASH_LIMIT");
        assertThat(r.getHeaders().getFirst("Retry-After")).isNull();
    }

    @Test
    @Order(4)
    void coinsOnlyBookingsAreNotChecked() {
        UUID carol = UUID.randomUUID();
        for (int i = 0; i < 5; i++) {
            assertThat(create(carol, 1, price / 100, null, UUID.randomUUID().toString()).getStatusCode().value()).isEqualTo(202);
        }
    }

    @Test
    @Order(5)
    void withRedisDownTheRulesFailOpen() {
        redis.stop();
        UUID dave = UUID.randomUUID();
        for (String card : List.of("tok_a", "tok_b", "tok_c", "tok_d", "tok_e")) {
            assertThat(create(dave, 1, 0, card, UUID.randomUUID().toString()).getStatusCode().value()).isEqualTo(202);
        }
    }

    ResponseEntity<String> create(UUID user, int passengers, long coins, String card, String idempotencyKey) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(token(user));
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set("Idempotency-Key", idempotencyKey);
        List<Map<String, Object>> pax = new ArrayList<>();
        for (int i = 0; i < passengers; i++) {
            pax.add(Map.of("first_name", "Asha", "last_name", "Rao", "dob", "1990-01-01", "gender", "F"));
        }
        Map<String, Object> body = new java.util.HashMap<>(Map.of("fare_bucket_id", fare, "coins_to_use", coins, "passengers", pax));
        if (card != null) {
            body.put("card_token", card);
        }
        return http.exchange("/api/bookings", HttpMethod.POST, new HttpEntity<>(body, h), String.class);
    }

    String token(UUID user) {
        Instant now = CLOCK.instant();
        JwtClaimsSet claims = JwtClaimsSet.builder().issuer("travel-rewards").subject(user.toString())
                .audience(List.of("travel-rewards-api")).issuedAt(now).expiresAt(now.plus(Duration.ofMinutes(15)))
                .claim("scope", "user").build();
        return JwtSupport.encoder(keys.publicKey(), keys.privateKeyForTestsOnly(), "test")
                .encode(JwtEncoderParameters.from(JwsHeader.with(SignatureAlgorithm.RS256).build(), claims)).getTokenValue();
    }
}
