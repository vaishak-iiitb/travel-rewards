package com.travelrewards.booking.rewards;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import com.travelrewards.commons.error.UnauthorizedException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** The real client against a stub rewards (JDK HttpServer): what it reads, and how it fails. */
class HttpRewardsWalletClientTest {

    record Reply(int status, String body, long delayMs) {}

    static final AtomicReference<Reply> REPLY = new AtomicReference<>();
    static final AtomicReference<String> SEEN_AUTH = new AtomicReference<>();
    static HttpServer server;
    static SimpleMeterRegistry meters = new SimpleMeterRegistry();
    static HttpRewardsWalletClient client;

    @BeforeAll
    static void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/wallet", exchange -> {
            SEEN_AUTH.set(exchange.getRequestHeaders().getFirst("Authorization"));
            Reply r = REPLY.get();
            try {
                Thread.sleep(r.delayMs());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] bytes = r.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(r.status(), bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.start();
        client = new HttpRewardsWalletClient("http://127.0.0.1:" + server.getAddress().getPort(),
                Duration.ofMillis(500), Duration.ofMillis(300), meters);
    }

    @AfterAll
    static void stop() {
        server.stop(0);
    }

    @Test
    void readsAvailableCoinsWithTheCallersToken() {
        REPLY.set(new Reply(200, "{\"user_id\":\"u\",\"available\":263,\"reserved\":10,\"total\":273}", 0));
        assertThat(client.availableCoins("abc.def.ghi")).hasValue(263);
        assertThat(SEEN_AUTH.get()).isEqualTo("Bearer abc.def.ghi");
    }

    @Test
    void a401FromRewardsIsAnAuthenticationFailureHere() {
        REPLY.set(new Reply(401, "{\"error_code\":\"UNAUTHENTICATED\"}", 0));
        assertThatThrownBy(() -> client.availableCoins("revoked")).isInstanceOf(UnauthorizedException.class);
    }

    @Test
    void errorsTimeoutsAndOddBodiesMeanUnknown() {
        double before = meters.counter("booking.rewards.wallet.unavailable").count();
        REPLY.set(new Reply(503, "{}", 0));
        assertThat(client.availableCoins("t")).isEmpty();
        REPLY.set(new Reply(200, "{\"something\":1}", 0));
        assertThat(client.availableCoins("t")).isEmpty();
        REPLY.set(new Reply(200, "{\"available\":5}", 1500));
        long start = System.nanoTime();
        assertThat(client.availableCoins("t")).isEmpty();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).as("gave up at the read timeout")
                .isLessThan(Duration.ofMillis(1200));
        assertThat(meters.counter("booking.rewards.wallet.unavailable").count() - before).isEqualTo(3);
    }

    @Test
    void anUnreachableRewardsMeansUnknown() {
        HttpRewardsWalletClient nowhere = new HttpRewardsWalletClient("http://127.0.0.1:1", Duration.ofMillis(200),
                Duration.ofMillis(200), new SimpleMeterRegistry());
        assertThat(nowhere.availableCoins("t")).isEmpty();
    }
}
