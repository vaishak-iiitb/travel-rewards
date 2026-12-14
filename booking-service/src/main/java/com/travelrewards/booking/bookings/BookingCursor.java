package com.travelrewards.booking.bookings;

import com.travelrewards.commons.error.BadRequestException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

/** Opaque keyset cursor over (created_at DESC, id DESC); same "v1|kind|..." format as rewards' cursors. */
final class BookingCursor {

    record Key(Instant createdAt, UUID id) {}

    private BookingCursor() {}

    static String of(Instant createdAt, UUID id) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(("v1|b|" + createdAt + "|" + id).getBytes(StandardCharsets.UTF_8));
    }

    static Key parse(String cursor) {
        try {
            String[] p = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8).split("\\|");
            if (p.length != 4 || !"v1".equals(p[0]) || !"b".equals(p[1])) {
                throw invalid();
            }
            return new Key(Instant.parse(p[2]), UUID.fromString(p[3]));
        } catch (BadRequestException e) {
            throw e;
        } catch (RuntimeException e) {
            throw invalid();
        }
    }

    private static BadRequestException invalid() {
        return new BadRequestException("INVALID_CURSOR", "The cursor is not valid for this list");
    }
}
