package com.travelrewards.booking;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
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
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * S24 (ADR-24): the metrics a dashboard and an alert rely on are exposed; logs are JSON with the
 * request's correlation id and user id; and no personal data (names, dates of birth, card tokens)
 * reaches the log.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "booking.seed.enabled=false")
@ActiveProfiles("json-logs")
@AutoConfigureObservability // Spring Boot turns metric exporters (Prometheus) off in tests unless asked
@ExtendWith(OutputCaptureExtension.class)
@Testcontainers
class ObservabilityIntegrationTest {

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

    @Test
    void prometheusExposesTheRedHistogramAndTheSagaAndOutboxGaugesWithoutAToken() {
        http.getForEntity("/api/flights/search?origin=DEL&destination=BOM&date=2026-06-15", String.class); // one request to measure
        ResponseEntity<String> r = http.getForEntity("/actuator/prometheus", String.class);
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        assertThat(r.getBody()).contains(
                "http_server_requests_seconds_bucket",
                "application=\"booking-service\"",
                "booking_saga_stuck",
                "booking_saga_in_flight",
                "booking_outbox_unpublished",
                "booking_outbox_lag_seconds",
                "booking_holds_active");
    }

    @Test
    void aRequestLogsJsonWithItsCorrelationAndUserIdAndNoPersonalData(CapturedOutput output) throws Exception {
        seeder.seed(LocalDate.of(2026, 6, 13), 3);
        UUID fare = jdbc.sql("SELECT id FROM fare_buckets WHERE fare_class = 'Q' ORDER BY id LIMIT 1").query(UUID.class).single();
        UUID user = UUID.randomUUID();
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(token(user));
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set("Idempotency-Key", UUID.randomUUID().toString());
        h.set("X-Correlation-Id", "corr-obs-test-1");
        Map<String, Object> body = Map.of("fare_bucket_id", fare, "coins_to_use", 10, "card_token", "tok_visa_secret_42",
                "passengers", List.of(Map.of("first_name", "Zorabelle", "last_name", "Quixandra", "dob", "1987-03-21", "gender", "F")));

        ResponseEntity<String> r = http.exchange("/api/bookings", HttpMethod.POST, new HttpEntity<>(body, h), String.class);
        assertThat(r.getStatusCode().value()).isEqualTo(202);

        JsonNode accepted = output.getOut().lines().filter(l -> l.startsWith("{") && l.contains("booking accepted"))
                .map(this::parse).findFirst().orElseThrow(() -> new AssertionError("no JSON 'booking accepted' line in:\n" + output));
        assertThat(accepted.path("correlationId").asText()).isEqualTo("corr-obs-test-1");
        assertThat(accepted.path("userId").asText()).isEqualTo(user.toString());
        assertThat(accepted.path("level").asText()).isEqualTo("INFO");
        assertThat(output.getAll()).doesNotContain("Zorabelle", "Quixandra", "1987-03-21", "tok_visa_secret_42");
    }

    @Test
    void theRequestRecordsRedactPersonalDataWhenPrinted() {
        var req = new com.travelrewards.booking.bookings.CreateBookingRequest(UUID.randomUUID(),
                List.of(new com.travelrewards.booking.bookings.CreateBookingRequest.PassengerInput("Zorabelle", "Quixandra",
                        LocalDate.of(1987, 3, 21), "F")), 10L, "tok_visa_secret_42");
        assertThat(req.toString()).contains("passengers=1").doesNotContain("Zorabelle", "Quixandra", "1987", "tok_visa_secret_42");
    }

    private JsonNode parse(String line) {
        try {
            return json.readTree(line);
        } catch (Exception e) {
            throw new IllegalStateException(line, e);
        }
    }

    private String token(UUID user) {
        JwtEncoder encoder = JwtSupport.encoder(keys.publicKey(), keys.privateKeyForTestsOnly(), "test");
        Instant now = CLOCK.instant();
        JwtClaimsSet claims = JwtClaimsSet.builder().issuer("travel-rewards").subject(user.toString())
                .audience(List.of("travel-rewards-api")).issuedAt(now).expiresAt(now.plus(Duration.ofMinutes(15)))
                .claim("scope", "user").build();
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(SignatureAlgorithm.RS256).build(), claims)).getTokenValue();
    }
}
