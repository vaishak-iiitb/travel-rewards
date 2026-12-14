package com.travelrewards.booking.clients;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;
import java.util.UUID;

/** REST adapter: the payment simulator with its API key. Amounts in INR paise; card tokens only. */
public class HttpPaymentClient implements PaymentClient {

    private final ResilientHttp http;
    private final String apiKey;

    public HttpPaymentClient(ResilientHttp http, String apiKey) {
        this.http = http;
        this.apiKey = apiKey;
    }

    @Override
    public RemoteResult<Payment> authorize(String merchantRef, long amountPaise, String cardToken, String idempotencyKey) {
        return http.post("authorize", "/payments/authorizations",
                Map.of("merchant_ref", merchantRef, "amount_paise", amountPaise, "currency", "INR", "card_token", cardToken),
                ResilientHttp.headers(apiKey, idempotencyKey), HttpPaymentClient::payment, 402);
    }

    @Override
    public RemoteResult<Payment> capture(UUID paymentId, String idempotencyKey) {
        return http.post("capture", "/payments/" + paymentId + "/capture", null,
                ResilientHttp.headers(apiKey, idempotencyKey), HttpPaymentClient::payment);
    }

    @Override
    public RemoteResult<Payment> refund(UUID paymentId, String idempotencyKey) {
        return http.post("refund", "/payments/" + paymentId + "/refund", null,
                ResilientHttp.headers(apiKey, idempotencyKey), HttpPaymentClient::payment);
    }

    @Override
    public RemoteResult<Voided> voidByReference(String merchantRef, String idempotencyKey) {
        return http.post("void", "/payments/void-by-reference", Map.of("merchant_ref", merchantRef),
                ResilientHttp.headers(apiKey, idempotencyKey), j -> new Voided(j.path("outcome").asText()));
    }

    @Override
    public RemoteResult<java.util.Optional<Payment>> findByReference(String merchantRef) {
        String path = "/payments/by-reference/" + java.net.URLEncoder.encode(merchantRef, java.nio.charset.StandardCharsets.UTF_8);
        return http.get("find", path, Map.of(org.springframework.http.HttpHeaders.AUTHORIZATION, "Bearer " + apiKey),
                j -> j.has("payment_id") ? java.util.Optional.of(payment(j)) : java.util.Optional.empty(), 404);
    }

    private static Payment payment(JsonNode j) {
        String decline = j.path("decline_code").asText(null);
        return new Payment(UUID.fromString(j.path("payment_id").asText()), j.path("status").asText(), decline);
    }
}
