package com.travelrewards.e2e.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** What a client (and an operator) can do, over HTTP only, plus test-data setup that has no API. */
public final class Api {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(2)).build();
    private static final Set<UUID> USED_BUCKETS = ConcurrentHashMap.newKeySet();

    private final Stack stack;

    public Api(Stack stack) {
        this.stack = stack;
    }

    public record User(UUID id, String token) {}

    public record Response(int status, JsonNode body) {
        public String errorCode() {
            return body.path("error_code").asText(null);
        }
    }

    public record Wallet(long available, long reserved) {}

    // ------------------------------------------------------------------ rewards

    public User newUser() {
        String email = "e2e-" + UUID.randomUUID() + "@example.test";
        String creds = "{\"email\":\"" + email + "\",\"password\":\"correct horse battery\"}";
        check(post(stack.rewards.baseUrl() + "/api/auth/register", null, null, creds), 201, 200);
        JsonNode login = check(post(stack.rewards.baseUrl() + "/api/auth/login", null, null, creds), 200).body;
        return new User(UUID.fromString(login.path("user_id").asText()), login.path("access_token").asText());
    }

    /** Earns coins the real way: card transactions through Kafka into the rewards consumer. Returns the settled balance. */
    public long earn(User u, int transactions, long seed) {
        Path sim = ServiceProcess.requireJar(stack.repoRoot, "spend-simulator");
        try {
            Process p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-jar",
                    sim.toString(), "--bootstrap-servers=" + stack.kafka.getBootstrapServers(), "--user-ids=" + u.id,
                    "--count=" + transactions, "--duplicate-pct=0", "--refund-pct=0", "--out-of-order-pct=0", "--seed=" + seed)
                    .redirectErrorStream(true).redirectOutput(stack.work().resolve("logs/simulator-" + u.id + ".log").toFile())
                    .start();
            if (p.waitFor() != 0) {
                throw new IllegalStateException("spend-simulator failed; see e2e-tests/target/e2e/logs");
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        long[] last = {-1};
        Wait.until("coins credited and settled for " + u.id, Duration.ofSeconds(60), () -> {
            long now = wallet(u).available;
            boolean settled = now > 0 && now == last[0];
            last[0] = now;
            if (!settled) {
                Wait.sleep(Duration.ofMillis(1500));
            }
            return settled;
        });
        return last[0];
    }

    public Wallet wallet(User u) {
        JsonNode w = check(get(stack.rewards.baseUrl() + "/api/wallet", u.token), 200).body;
        return new Wallet(w.path("available").asLong(), w.path("reserved").asLong());
    }

    // ------------------------------------------------------------------ booking

    /**
     * A fare bucket nobody else in this run has touched, departing in 3+ days, optionally shrunk to
     * {@code seats} (total and available together, so invariant 1 still holds). Returns its id.
     */
    public UUID freshBucket(int seats) {
        for (Map<String, Object> row : stack.bookingDb.rows("""
                SELECT fb.id FROM fare_buckets fb JOIN flight_instances fi ON fi.id = fb.flight_instance_id
                WHERE fb.seats_available = fb.seats_total AND fb.cabin = 'ECONOMY'
                  AND fi.departure_at > now() + interval '3 days'
                ORDER BY fi.departure_at, fb.id LIMIT 500""")) {
            UUID id = (UUID) row.get("id");
            if (USED_BUCKETS.add(id)) {
                if (seats > 0) {
                    stack.bookingDb.update("UPDATE fare_buckets SET seats_total = ?, seats_available = ? WHERE id = ?", seats, seats, id);
                }
                return id;
            }
        }
        throw new IllegalStateException("no untouched fare bucket left");
    }

    public long pricePaise(UUID bucket) {
        return stack.bookingDb.scalar("SELECT price_paise FROM fare_buckets WHERE id = ?", bucket);
    }

    public Response book(User u, String key, UUID bucket, int passengers, long coins, String cardToken) {
        ObjectNode body = JSON.createObjectNode();
        body.put("fare_bucket_id", bucket.toString());
        body.put("coins_to_use", coins);
        if (cardToken != null) {
            body.put("card_token", cardToken);
        }
        ArrayNode pax = body.putArray("passengers");
        for (int i = 0; i < passengers; i++) {
            pax.addObject().put("first_name", "Pax" + (char) ('A' + i)).put("last_name", "Test")
                    .put("dob", "1990-01-0" + (1 + i % 9)).put("gender", "X");
        }
        return post(stack.booking.baseUrl() + "/api/bookings", u.token, key, body.toString());
    }

    /** POST /api/bookings/{id}/cancel (S27); no Idempotency-Key: it is idempotent by state. */
    public Response cancel(User u, UUID id) {
        return post(stack.booking.baseUrl() + "/api/bookings/" + id + "/cancel", u.token, null, "");
    }

    /** Polls the booking until its status is {@code status}. */
    public JsonNode awaitStatus(User u, UUID id, String status, Duration timeout) {
        JsonNode[] last = new JsonNode[1];
        Wait.until("booking " + id + " to be " + status, timeout, () -> {
            try {
                last[0] = booking(u, id);
            } catch (RuntimeException booksDown) {
                return false; // booking-service restarting
            }
            return status.equals(last[0].path("status").asText());
        });
        return last[0];
    }

    public JsonNode booking(User u, UUID id) {
        return check(get(stack.booking.baseUrl() + "/api/bookings/" + id, u.token), 200).body;
    }

    /** Polls the booking until it leaves PENDING (the saga ended). */
    public JsonNode awaitOutcome(User u, UUID id, Duration timeout) {
        JsonNode[] last = new JsonNode[1];
        Wait.until("booking " + id + " to leave PENDING", timeout, () -> {
            try {
                last[0] = booking(u, id);
            } catch (RuntimeException booksDown) {
                return false; // booking-service restarting
            }
            return !"PENDING".equals(last[0].path("status").asText());
        });
        return last[0];
    }

    /** Waits until the saga's step log shows {@code step} STARTED (it is in flight now). Reads the DB: the API may be down. */
    public void awaitStepStarted(UUID bookingId, String step, Duration timeout) {
        Wait.until(step + " started for " + bookingId, timeout, () -> stack.bookingDb.scalar("""
                SELECT COUNT(*) FROM saga_step_log l JOIN saga_instances s ON s.id = l.saga_id
                WHERE s.booking_id = ? AND l.step = ? AND l.outcome = 'STARTED'""", bookingId, step) > 0);
    }

    // ------------------------------------------------------------------ payment chaos (operator API)

    public void chaos(Map<String, Object> knobs) {
        ObjectNode body = JSON.createObjectNode();
        body.put("latency_ms", 0).put("error_pct", 0.0).put("decline_pct", 0.0).put("drop_response_pct", 0.0)
                .put("drop_response_hold_ms", 5000).put("duplicate_webhook_pct", 0.0).put("seed", 42);
        knobs.forEach((k, v) -> body.set(k, JSON.valueToTree(v)));
        check(send(HttpRequest.newBuilder(URI.create(stack.payment.baseUrl() + "/admin/chaos"))
                .header("Authorization", "Bearer " + Stack.PAYMENT_API_KEY).header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(body.toString()))), 200);
    }

    public void chaosOff() {
        check(post(stack.payment.baseUrl() + "/admin/chaos/reset", Stack.PAYMENT_API_KEY, null, ""), 200, 204);
    }

    // ------------------------------------------------------------------ plumbing

    private Response get(String url, String token) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).GET();
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        return send(b);
    }

    private Response post(String url, String token, String idempotencyKey, String json) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json));
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        if (idempotencyKey != null) {
            b.header("Idempotency-Key", idempotencyKey);
        }
        return send(b);
    }

    private static Response send(HttpRequest.Builder b) {
        try {
            HttpResponse<String> r = HTTP.send(b.timeout(Duration.ofSeconds(15)).build(), HttpResponse.BodyHandlers.ofString());
            JsonNode body = r.body() == null || r.body().isBlank() ? JSON.createObjectNode() : JSON.readTree(r.body());
            return new Response(r.statusCode(), body);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static Response check(Response r, int... ok) {
        for (int s : ok) {
            if (r.status == s) {
                return r;
            }
        }
        throw new IllegalStateException("unexpected HTTP " + r.status + ": " + r.body + " (wanted " + java.util.Arrays.toString(ok) + ")");
    }
}
