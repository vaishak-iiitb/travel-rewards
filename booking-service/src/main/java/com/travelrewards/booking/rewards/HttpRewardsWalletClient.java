package com.travelrewards.booking.rewards;

import com.fasterxml.jackson.databind.JsonNode;
import com.travelrewards.commons.error.UnauthorizedException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.OptionalLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

/**
 * GET rewards /api/wallet with the caller's bearer token, under a short timeout. Any failure other
 * than a 401 is reported as "unknown" (empty) and the caller fails open: the balance check is only
 * advisory, and the saga's coin reservation is the step that actually enforces it.
 */
public class HttpRewardsWalletClient implements RewardsWalletClient {

    private static final Logger log = LoggerFactory.getLogger(HttpRewardsWalletClient.class);

    private final RestClient http;
    private final Counter unavailable;

    public HttpRewardsWalletClient(String baseUrl, Duration connectTimeout, Duration readTimeout, MeterRegistry meters) {
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(connectTimeout).build());
        factory.setReadTimeout(readTimeout);
        this.http = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
        this.unavailable = Counter.builder("booking.rewards.wallet.unavailable")
                .description("balance pre-checks skipped because rewards did not answer").register(meters);
    }

    @Override
    public OptionalLong availableCoins(String userAccessToken) {
        try {
            JsonNode wallet = http.get().uri("/api/wallet").header("Authorization", "Bearer " + userAccessToken)
                    .retrieve().body(JsonNode.class);
            if (wallet == null || !wallet.path("available").canConvertToLong()) {
                throw new IllegalStateException("wallet response has no 'available'");
            }
            return OptionalLong.of(wallet.get("available").asLong());
        } catch (HttpClientErrorException e) {
            if (e.getStatusCode().isSameCodeAs(HttpStatus.UNAUTHORIZED)) {
                throw new UnauthorizedException("UNAUTHENTICATED", "Authentication required");
            }
            return unknown(e);
        } catch (RuntimeException e) {
            // timeouts surface as ResourceAccessException or CancellationException (see STATE known issues)
            return unknown(e);
        }
    }

    private OptionalLong unknown(RuntimeException e) {
        unavailable.increment();
        log.warn("rewards wallet unavailable, skipping the coin pre-check: {}", e.toString());
        return OptionalLong.empty();
    }
}
