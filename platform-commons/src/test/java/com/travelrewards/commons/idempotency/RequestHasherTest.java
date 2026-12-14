package com.travelrewards.commons.idempotency;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RequestHasherTest {

    @Test
    void sameContentDifferentKeyOrderHashesTheSame() {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("amountPaise", 10_000);
        a.put("coinsUsed", 200);

        Map<String, Object> b = new LinkedHashMap<>();
        b.put("coinsUsed", 200);
        b.put("amountPaise", 10_000);

        assertThat(RequestHasher.sha256(a)).isEqualTo(RequestHasher.sha256(b));
    }

    @Test
    void differentContentHashesDifferently() {
        Map<String, Object> a = Map.of("amountPaise", 10_000);
        Map<String, Object> b = Map.of("amountPaise", 10_001);

        assertThat(RequestHasher.sha256(a)).isNotEqualTo(RequestHasher.sha256(b));
    }

    @Test
    void hashIsA64CharacterHexString() {
        String hash = RequestHasher.sha256(Map.of("x", 1));
        assertThat(hash).hasSize(64).matches("[0-9a-f]{64}");
    }

    @Test
    void sameInputIsDeterministicAcrossCalls() {
        Map<String, Object> payload = Map.of("bookingId", "abc-123", "coins", 500);
        assertThat(RequestHasher.sha256(payload)).isEqualTo(RequestHasher.sha256(payload));
    }

    record WithDates(java.time.LocalDate dob, java.time.Instant at) {}

    /** Regression: the canonical mapper had no java.time module, so any request with a date threw. */
    @Test
    void requestsWithJavaTimeValuesHashStablyAndByValue() {
        var a = new WithDates(java.time.LocalDate.of(1990, 1, 2), java.time.Instant.parse("2026-06-15T10:00:00Z"));
        var same = new WithDates(java.time.LocalDate.of(1990, 1, 2), java.time.Instant.parse("2026-06-15T10:00:00Z"));
        var other = new WithDates(java.time.LocalDate.of(1990, 1, 3), java.time.Instant.parse("2026-06-15T10:00:00Z"));
        assertThat(RequestHasher.sha256(a)).isEqualTo(RequestHasher.sha256(same)).isNotEqualTo(RequestHasher.sha256(other));
    }
}
