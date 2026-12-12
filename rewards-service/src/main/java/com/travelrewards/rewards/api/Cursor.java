package com.travelrewards.rewards.api;

import com.travelrewards.commons.error.BadRequestException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

/**
 * Opaque keyset cursors. The client gets base64url text and sends it back unchanged; it must not
 * build or parse one. The "v1" prefix lets the format change later without breaking old links
 * (an unknown version is a 400, not a wrong page).
 */
final class Cursor {

    private static final Base64.Encoder ENC = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DEC = Base64.getUrlDecoder();

    private Cursor() {}

    /** Position after an entry in the ledger statement (entries are numbered by a sequence). */
    static String ofEntry(long entryId) {
        return encode("v1|e|" + entryId);
    }

    static long entryId(String cursor) {
        String[] parts = decode(cursor, "e", 3);
        try {
            return Long.parseLong(parts[2]);
        } catch (NumberFormatException e) {
            throw invalid();
        }
    }

    /** Position after a card transaction in (authorized_at DESC, id DESC) order. */
    static String ofTransaction(Instant authorizedAt, UUID id) {
        return encode("v1|t|" + authorizedAt + "|" + id);
    }

    record TxnKey(Instant authorizedAt, UUID id) {}

    static TxnKey transaction(String cursor) {
        String[] parts = decode(cursor, "t", 4);
        try {
            return new TxnKey(Instant.parse(parts[2]), UUID.fromString(parts[3]));
        } catch (RuntimeException e) {
            throw invalid();
        }
    }

    private static String encode(String raw) {
        return ENC.encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    private static String[] decode(String cursor, String kind, int expectedParts) {
        String raw;
        try {
            raw = new String(DEC.decode(cursor), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw invalid();
        }
        String[] parts = raw.split("\\|");
        if (parts.length != expectedParts || !"v1".equals(parts[0]) || !kind.equals(parts[1])) {
            throw invalid();
        }
        return parts;
    }

    private static BadRequestException invalid() {
        return new BadRequestException("INVALID_CURSOR", "The cursor is not valid for this list");
    }
}
