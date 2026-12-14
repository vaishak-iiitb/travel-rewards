package com.travelrewards.rewards.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.travelrewards.commons.security.JwtSupport;
import com.travelrewards.commons.security.PemKeys;
import com.travelrewards.commons.security.ServiceTokenIssuer;
import com.travelrewards.rewards.testsupport.MutableClock;
import java.security.KeyPair;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * S12 auth end to end over HTTP: real Postgres (users, refresh tokens), real
 * Redis (denylist), real Spring Security filter chains, a movable clock.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "rewards.consumer.listeners-enabled=false", "spring.kafka.admin.auto-create=false", "rewards.jobs.enabled=false"})
@Testcontainers
@AutoConfigureObservability // S24: exporters (Prometheus) are off in tests unless asked
@ExtendWith(OutputCaptureExtension.class)
class AuthIntegrationTest {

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
    @Autowired AuthProperties props;
    final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void resetClock() {
        CLOCK.set(START);
    }

    // --------------------------------------------------------------- register / login

    @Test
    void registerLoginAndReadOwnProfile() throws Exception {
        String email = email();
        ResponseEntity<String> reg = post("/api/auth/register", Map.of("email", email, "password", "correct horse battery"), null);
        assertThat(reg.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID userId = UUID.fromString(body(reg).get("user_id").asText());

        JsonNode tokens = login(email, "correct horse battery");
        assertThat(tokens.get("token_type").asText()).isEqualTo("Bearer");
        assertThat(tokens.get("expires_in").asLong()).isEqualTo(900);
        assertThat(tokens.get("user_id").asText()).isEqualTo(userId.toString());

        ResponseEntity<String> me = get("/api/me", tokens.get("access_token").asText());
        assertThat(me.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(body(me).get("email").asText()).isEqualTo(email);
        assertThat(body(me).get("user_id").asText()).isEqualTo(userId.toString());
    }

    @Test
    void emailsAreCaseInsensitive() throws Exception {
        String email = email();
        post("/api/auth/register", Map.of("email", email.toUpperCase(), "password", "correct horse battery"), null);
        assertThat(login(email, "correct horse battery").get("access_token")).isNotNull();
    }

    @Test
    void wrongPasswordAndUnknownEmailGiveTheSame401() throws Exception {
        String email = register();
        ResponseEntity<String> wrong = post("/api/auth/login", Map.of("email", email, "password", "not the password"), null);
        ResponseEntity<String> unknown = post("/api/auth/login", Map.of("email", email(), "password", "not the password"), null);
        assertThat(wrong.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(unknown.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(body(wrong).get("error_code").asText()).isEqualTo("INVALID_CREDENTIALS");
        assertThat(body(unknown).get("detail")).isEqualTo(body(wrong).get("detail"));
    }

    @Test
    void duplicateRegistrationIs409AndBadInputIs422() throws Exception {
        String email = register();
        assertThat(post("/api/auth/register", Map.of("email", email, "password", "another long password"), null)
                .getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        ResponseEntity<String> bad = post("/api/auth/register", Map.of("email", "not-an-email", "password", "short"), null);
        assertThat(bad.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(body(bad).get("fields").has("email")).isTrue();
        assertThat(body(bad).get("fields").has("password")).isTrue();
    }

    @Test
    void passwordsAreStoredAsBcryptHashesNeverPlaintext() throws Exception {
        String email = register();
        String hash = jdbcHash(email);
        assertThat(hash).startsWith("$2").doesNotContain("correct horse battery");
    }

    // --------------------------------------------------------------- access tokens

    @Test
    void missingGarbageTamperedForeignAndExpiredTokensAreAll401() throws Exception {
        String token = login(register(), "correct horse battery").get("access_token").asText();
        assertThat(get("/api/me", null).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(get("/api/me", "garbage").getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        String[] parts = token.split("\\.");
        String tampered = parts[0] + "." + parts[1].substring(0, parts[1].length() - 2) + "AA." + parts[2];
        assertThat(get("/api/me", tampered).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        KeyPair other = PemKeys.generate();
        JwtEncoder forger = JwtSupport.encoder((RSAPublicKey) other.getPublic(), (RSAPrivateKey) other.getPrivate(), "user-1");
        String forged = new AccessTokenIssuer(forger, CLOCK, props).issue(UUID.randomUUID()).value();
        assertThat(get("/api/me", forged).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        assertThat(get("/api/me", token).getStatusCode()).isEqualTo(HttpStatus.OK);
        CLOCK.advance(Duration.ofMinutes(15).plusSeconds(1));
        assertThat(get("/api/me", token).getStatusCode()).as("expired").isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void anotherUsersResourceIs404NotTheirData() throws Exception {
        JsonNode alice = login(register(), "correct horse battery");
        JsonNode bob = login(register(), "correct horse battery");
        String aliceToken = alice.get("access_token").asText();

        assertThat(get("/api/users/" + alice.get("user_id").asText(), aliceToken).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<String> idor = get("/api/users/" + bob.get("user_id").asText(), aliceToken);
        assertThat(idor.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(idor.getBody()).doesNotContain(bob.get("user_id").asText() + "@");
    }

    // --------------------------------------------------------------- refresh rotation

    @Test
    void refreshRotatesAndReusingARotatedTokenRevokesTheWholeFamily() throws Exception {
        JsonNode first = login(register(), "correct horse battery");
        String r1 = first.get("refresh_token").asText();

        ResponseEntity<String> rotated = post("/api/auth/refresh", Map.of("refresh_token", r1), null);
        assertThat(rotated.getStatusCode()).isEqualTo(HttpStatus.OK);
        String r2 = body(rotated).get("refresh_token").asText();
        assertThat(r2).isNotEqualTo(r1);
        assertThat(get("/api/me", body(rotated).get("access_token").asText()).getStatusCode()).isEqualTo(HttpStatus.OK);

        // r1 presented again: reuse -> 401, and r2 (the legitimate successor) is revoked too.
        assertThat(post("/api/auth/refresh", Map.of("refresh_token", r1), null).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(post("/api/auth/refresh", Map.of("refresh_token", r2), null).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void anExpiredRefreshTokenIsRejected() throws Exception {
        String r = login(register(), "correct horse battery").get("refresh_token").asText();
        CLOCK.advance(Duration.ofDays(31));
        assertThat(post("/api/auth/refresh", Map.of("refresh_token", r), null).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void concurrentRefreshesOfOneTokenNeverYieldTwoLiveSessions() throws Exception {
        String r = login(register(), "correct horse battery").get("refresh_token").asText();
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CyclicBarrier barrier = new CyclicBarrier(threads);
        List<Future<ResponseEntity<String>>> results = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            results.add(pool.submit(() -> {
                barrier.await();
                return post("/api/auth/refresh", Map.of("refresh_token", r), null);
            }));
        }
        List<String> issued = new ArrayList<>();
        for (Future<ResponseEntity<String>> f : results) {
            ResponseEntity<String> resp = f.get();
            if (resp.getStatusCode() == HttpStatus.OK) {
                issued.add(body(resp).get("refresh_token").asText());
            }
        }
        pool.shutdown();
        assertThat(issued).hasSizeLessThanOrEqualTo(1);
        for (String token : issued) {
            // the reuse attempts by the other threads revoked the family, including the one winner
            assertThat(post("/api/auth/refresh", Map.of("refresh_token", token), null).getStatusCode())
                    .isEqualTo(HttpStatus.UNAUTHORIZED);
        }
    }

    // --------------------------------------------------------------- logout

    @Test
    void logoutRevokesTheAccessTokenAndTheRefreshFamily() throws Exception {
        JsonNode tokens = login(register(), "correct horse battery");
        String access = tokens.get("access_token").asText();
        ResponseEntity<String> out = post("/api/auth/logout", Map.of("refresh_token", tokens.get("refresh_token").asText()), access);
        assertThat(out.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

        assertThat(get("/api/me", access).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(post("/api/auth/refresh", Map.of("refresh_token", tokens.get("refresh_token").asText()), null)
                .getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    // --------------------------------------------------------------- service tokens

    @Test
    void internalEndpointsAcceptOnlyServiceTokensWithTheRightScope() throws Exception {
        JwtEncoder serviceEncoder = JwtSupport.encoder(keys.servicePublic(), keys.servicePrivateForTestsOnly(), "svc-1");
        String good = new ServiceTokenIssuer(serviceEncoder, CLOCK, "booking-service", "rewards-service",
                List.of("rewards:reserve"), Duration.ofMinutes(5)).token();
        String wrongScope = new ServiceTokenIssuer(serviceEncoder, CLOCK, "booking-service", "rewards-service",
                List.of("rewards:read"), Duration.ofMinutes(5)).token();
        String wrongIssuer = new ServiceTokenIssuer(serviceEncoder, CLOCK, "evil-service", "rewards-service",
                List.of("rewards:reserve"), Duration.ofMinutes(5)).token();
        String userToken = login(register(), "correct horse battery").get("access_token").asText();

        ResponseEntity<String> ok = get("/internal/ping", good);
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(body(ok).get("caller").asText()).isEqualTo("booking-service");
        assertThat(get("/internal/ping", wrongScope).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(get("/internal/ping", wrongIssuer).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(get("/internal/ping", userToken).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(get("/internal/ping", null).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(get("/api/me", good).getStatusCode()).as("service token on a user API").isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void healthIsPublic() {
        assertThat(http.getForEntity("/actuator/health", String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    // --------------------------------------------------------------- helpers

    @Autowired org.springframework.jdbc.core.simple.JdbcClient jdbc;

    String jdbcHash(String email) {
        return jdbc.sql("SELECT password_hash FROM users WHERE email = :e").param("e", email).query(String.class).single();
    }

    static String email() {
        return "user-" + UUID.randomUUID() + "@example.test";
    }

    // --- S24: observability ---

    @Test
    void prometheusIsPublicAndCarriesTheServiceLabelAndTheWalletLockTimer() {
        ResponseEntity<String> r = http.getForEntity("/actuator/prometheus", String.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(r.getBody()).contains("application=\"rewards-service\"", "rewards_wallet_lock_wait_seconds",
                "http_server_requests_seconds_bucket");
    }

    @Test
    void neitherTheEmailNorThePasswordIsEverLogged(CapturedOutput output) throws Exception {
        String email = register();
        login(email, "correct horse battery");
        post("/api/auth/login", Map.of("email", email, "password", "wrong-password-xyz"), null);
        assertThat(output.getAll()).doesNotContain(email, "correct horse battery", "wrong-password-xyz");
    }

    String register() {
        String email = email();
        ResponseEntity<String> r = post("/api/auth/register", Map.of("email", email, "password", "correct horse battery"), null);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return email;
    }

    JsonNode login(String email, String password) throws Exception {
        ResponseEntity<String> r = post("/api/auth/login", Map.of("email", email, "password", password), null);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        return body(r);
    }

    ResponseEntity<String> post(String path, Object body, String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) {
            headers.setBearerAuth(token);
        }
        return http.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }

    ResponseEntity<String> get(String path, String token) {
        HttpHeaders headers = new HttpHeaders();
        if (token != null) {
            headers.setBearerAuth(token);
        }
        return http.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }

    JsonNode body(ResponseEntity<String> response) throws Exception {
        return json.readTree(response.getBody());
    }
}
