package com.travelrewards.rewards.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.travelrewards.rewards.testsupport.MutableClock;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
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
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * S25: login guessing is throttled per client IP, and the login limit fails CLOSED: with Redis down,
 * login answers 503 instead of allowing unlimited attempts. The last test stops Redis, so it runs last.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "rewards.consumer.listeners-enabled=false", "spring.kafka.admin.auto-create=false", "rewards.jobs.enabled=false",
        "rewards.ratelimit.enabled=true", "rewards.ratelimit.login.burst=3", "rewards.ratelimit.login.per-minute=3",
        "rewards.ratelimit.register.burst=50", "rewards.ratelimit.register.per-minute=50"})
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@Testcontainers
class LoginRateLimitIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    static final MutableClock CLOCK = new MutableClock(Instant.parse("2026-06-15T10:00:00Z"));

    @TestConfiguration
    static class Config {
        @Bean @Primary Clock testClock() { return CLOCK; }
    }

    @Autowired TestRestTemplate http;
    final ObjectMapper json = new ObjectMapper();

    @Test
    @Order(1)
    void passwordGuessingFromOneAddressIsCutOffWith429() throws Exception {
        String email = "rl-" + UUID.randomUUID() + "@example.test";
        assertThat(post("/api/auth/register", email, "correct horse battery").getStatusCode().value()).isEqualTo(201);
        for (int i = 0; i < 3; i++) {
            assertThat(post("/api/auth/login", email, "guess-" + i).getStatusCode().value()).isEqualTo(401);
        }
        ResponseEntity<String> limited = post("/api/auth/login", email, "correct horse battery");
        assertThat(limited.getStatusCode().value()).as("even the right password waits").isEqualTo(429);
        assertThat(limited.getHeaders().getFirst("Retry-After")).isEqualTo("20");
        assertThat(json.readTree(limited.getBody()).path("error_code").asText()).isEqualTo("RATE_LIMITED");

        CLOCK.advance(Duration.ofSeconds(20));
        assertThat(post("/api/auth/login", email, "correct horse battery").getStatusCode().value()).isEqualTo(200);
    }

    @Test
    @Order(2)
    void withRedisDownLoginFailsClosedWith503() throws Exception {
        CLOCK.advance(Duration.ofMinutes(5));
        redis.stop();
        ResponseEntity<String> r = post("/api/auth/login", "anyone@example.test", "whatever");
        assertThat(r.getStatusCode().value()).isEqualTo(503);
        assertThat(json.readTree(r.getBody()).path("error_code").asText()).isEqualTo("RATE_LIMITER_UNAVAILABLE");
        assertThat(r.getHeaders().getFirst("Retry-After")).isEqualTo("1");
    }

    ResponseEntity<String> post(String path, String email, String password) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        return http.postForEntity(path, new HttpEntity<>(Map.of("email", email, "password", password), h), String.class);
    }
}
