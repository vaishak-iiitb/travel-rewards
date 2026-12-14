package com.travelrewards.commons.idempotency;

import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Hashes a request payload to a stable SHA-256 hex string, so
 * {@link IdempotencyService} can detect "same key, different payload" (a
 * client bug or an attempted key-reuse attack) per ADR-20 rule 6. Object
 * property order and map key order are both normalized (Jackson's
 * {@code SORT_PROPERTIES_ALPHABETICALLY} / {@code ORDER_MAP_ENTRIES_BY_KEYS})
 * before hashing, so semantically-identical JSON with keys in a different
 * order still hashes the same.
 */
public final class RequestHasher {

    private static final ObjectMapper CANONICAL_MAPPER = new ObjectMapper()
            .registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule())
            .configure(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS, false) // ISO-8601 text
            .configure(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY, true)
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    private RequestHasher() {}

    public static String sha256(Object payload) {
        try {
            byte[] canonicalBytes = CANONICAL_MAPPER.writeValueAsBytes(payload);
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(canonicalBytes);
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 is guaranteed present on every JVM; this is not a reachable runtime failure.
            throw new IllegalStateException("SHA-256 unavailable", e);
        } catch (Exception e) {
            throw new IllegalArgumentException("Could not serialize payload for hashing", e);
        }
    }
}
