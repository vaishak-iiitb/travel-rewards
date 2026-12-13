package com.travelrewards.booking.clients;

import com.fasterxml.jackson.databind.JsonNode;
import com.travelrewards.commons.security.ServiceTokenIssuer;
import java.util.Map;
import java.util.UUID;

/** REST adapter: rewards /internal/reservations with a booking-service token (scope rewards:reserve). */
public class HttpRewardsClient implements RewardsClient {

    private final ResilientHttp http;
    private final ServiceTokenIssuer tokens;

    public HttpRewardsClient(ResilientHttp http, ServiceTokenIssuer tokens) {
        this.http = http;
        this.tokens = tokens;
    }

    @Override
    public RemoteResult<Reservation> reserve(UUID userId, long coins, String bookingRef, int ttlSeconds, String idempotencyKey) {
        return http.post("reserve", "/internal/reservations",
                Map.of("user_id", userId, "amount", coins, "booking_ref", bookingRef, "ttl_seconds", ttlSeconds),
                ResilientHttp.headers(tokens.token(), idempotencyKey), HttpRewardsClient::reservation);
    }

    @Override
    public RemoteResult<Reservation> commit(UUID reservationId, String idempotencyKey) {
        return http.post("commit", "/internal/reservations/" + reservationId + "/commit", null,
                ResilientHttp.headers(tokens.token(), idempotencyKey), HttpRewardsClient::reservation);
    }

    @Override
    public RemoteResult<Release> releaseByBookingRef(String bookingRef, String idempotencyKey) {
        return http.post("release", "/internal/reservations/release-by-booking-ref", Map.of("booking_ref", bookingRef),
                ResilientHttp.headers(tokens.token(), idempotencyKey), j -> new Release(j.path("outcome").asText()));
    }

    @Override
    public RemoteResult<Refund> refundByBookingRef(String bookingRef, String idempotencyKey) {
        return http.post("refund", "/internal/reservations/refund-by-booking-ref", Map.of("booking_ref", bookingRef),
                ResilientHttp.headers(tokens.token(), idempotencyKey), j -> new Refund(j.path("outcome").asText()));
    }

    private static Reservation reservation(JsonNode j) {
        return new Reservation(UUID.fromString(j.path("reservation_id").asText()), j.path("status").asText(),
                j.path("amount").asLong());
    }
}
