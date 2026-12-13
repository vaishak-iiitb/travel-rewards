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
 * S25: booking's edge limits over real HTTP and Redis. Tiny limits so a burst is a handful of calls.
 * The last test stops Redis to show the fail-open policy (so it runs last).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "booking.seed.enabled=false", "booking.ratelimit.enabled=true",
        "booking.ratelimit.create-booking.burst=3", "booking.ratelimit.create-booking.per-minute=1",
        "booking.ratelimit.search.burst=2", "booking.ratelimit.search.per-minute=1"})
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@Testcontainers
class RateLimitIntegrationTest {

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

    @BeforeEach
    void seedOnce() {
        if (fare == null) {
            seeder.seed(LocalDate.of(2026, 6, 13), 3);
            fare = jdbc.sql("SELECT id FROM fare_buckets WHERE fare_class = 'Q' ORDER BY id LIMIT 1").query(UUID.class).single();
        }
    }

    @Test
    @Order(1)
    void aUserBurstingBookingsIsLimitedWith429AndRetryAfterAndOtherUsersAreNot() throws Exception {
        UUID alice = UUID.randomUUID();
        for (int i = 0; i < 3; i++) {
            assertThat(create(alice).getStatusCode().value()).isEqualTo(202);
        }
        ResponseEntity<String> limited = create(alice);
        assertThat(limited.getStatusCode().value()).isEqualTo(429);
        assertThat(limited.getHeaders().getFirst("Retry-After")).isEqualTo("60");
        assertThat(json.readTree(limited.getBody()).path("error_code").asText()).isEqualTo("RATE_LIMITED");

        assertThat(create(UUID.randomUUID()).getStatusCode().value()).as("bob has his own bucket").isEqualTo(202);

        CLOCK.advance(Duration.ofSeconds(60));
        assertThat(create(alice).getStatusCode().value()).as("one token refilled after a minute").isEqualTo(202);
    }

    @Test
    @Order(2)
    void anonymousSearchIsLimitedPerClientIp() {
        String url = "/api/flights/search?origin=DEL&destination=BOM&date=2026-06-14";
        assertThat(http.getForEntity(url, String.class).getStatusCode().value()).isEqualTo(200);
        assertThat(http.getForEntity(url, String.class).getStatusCode().value()).isEqualTo(200);
        assertThat(http.getForEntity(url, String.class).getStatusCode().value()).isEqualTo(429);
    }

    @Test
    @Order(3)
    void apiResponsesCarryTheSecurityHeaders() {
        CLOCK.advance(Duration.ofMinutes(5)); // refill the search bucket
        HttpHeaders h = http.getForEntity("/api/flights/search?origin=DEL&destination=BOM&date=2026-06-14", String.class).getHeaders();
        assertThat(h.getFirst("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(h.getFirst("X-Frame-Options")).isEqualTo("DENY");
        assertThat(h.getFirst("Cache-Control")).contains("no-store");
        assertThat(h.getFirst("Referrer-Policy")).isEqualTo("no-referrer");
        assertThat(h.getFirst("Content-Security-Policy")).isEqualTo("default-src 'none'; frame-ancestors 'none'");
    }

    @Test
    @Order(4)
    void withRedisDownBookingFailsOpenAndKeepsAcceptingBookings() {
        redis.stop();
        UUID carol = UUID.randomUUID();
        for (int i = 0; i < 5; i++) { // more than the burst: nothing limits while Redis is gone
            assertThat(create(carol).getStatusCode().value()).isEqualTo(202);
        }
    }

    ResponseEntity<String> create(UUID user) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(token(user));
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set("Idempotency-Key", UUID.randomUUID().toString());
        Map<String, Object> body = Map.of("fare_bucket_id", fare, "coins_to_use", 0, "card_token", "tok_visa",
                "passengers", List.of(Map.of("first_name", "Asha", "last_name", "Rao", "dob", "1990-01-01", "gender", "F")));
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
