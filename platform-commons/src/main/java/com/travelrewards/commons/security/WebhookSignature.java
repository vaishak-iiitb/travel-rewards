package com.travelrewards.commons.security;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;

/**
 * HMAC-SHA256 webhook signatures, in the common gateway style:
 * {@code Webhook-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, t + "." + raw body)>}.
 *
 * <p>Signing the timestamp with the body lets a receiver refuse replays older than its tolerance;
 * signing the <i>raw</i> bytes means the receiver must verify before parsing (re-serialised JSON
 * would not match). Comparison is constant-time. Simulated: the payment simulator signs its own
 * webhooks; no real gateway's scheme or keys are involved.
 */
public final class WebhookSignature {

    public static final String HEADER = "Webhook-Signature";

    private WebhookSignature() {}

    public static String sign(String secret, Instant at, String body) {
        if (secret == null || secret.isEmpty()) {
            throw new IllegalArgumentException("a webhook secret is required to sign");
        }
        long t = at.getEpochSecond();
        return "t=" + t + ",v1=" + hmac(secret, t + "." + body);
    }

    /**
     * @return true only if the header is well formed, its timestamp is within {@code tolerance} of
     *         {@code now} (either side), and its v1 MAC matches the body
     */
    public static boolean verify(String secret, String header, String body, Instant now, Duration tolerance) {
        if (header == null || secret == null || secret.isEmpty()) {
            return false;
        }
        Long t = null;
        String v1 = null;
        for (String part : header.split(",")) {
            String[] kv = part.trim().split("=", 2);
            if (kv.length != 2) {
                return false;
            }
            switch (kv[0]) {
                case "t" -> {
                    try {
                        t = Long.parseLong(kv[1]);
                    } catch (NumberFormatException e) {
                        return false;
                    }
                }
                case "v1" -> v1 = kv[1];
                default -> { } // ignore unknown schemes (forward compatibility)
            }
        }
        if (t == null || v1 == null) {
            return false;
        }
        if (Math.abs(now.getEpochSecond() - t) > tolerance.toSeconds()) {
            return false;
        }
        byte[] expected = hmac(secret, t + "." + body).getBytes(StandardCharsets.US_ASCII);
        return MessageDigest.isEqual(expected, v1.getBytes(StandardCharsets.US_ASCII));
    }

    private static String hmac(String secret, String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
