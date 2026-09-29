package com.travelrewards.commons.id;

import java.security.SecureRandom;
import java.time.Clock;
import java.util.UUID;

/**
 * UUIDv7 generator (RFC 9562): time-ordered UUIDs.
 *
 * <p>Layout (128 bits): 48-bit big-endian Unix millisecond timestamp, 4-bit
 * version (0111), 12 random bits, 2-bit variant (10), 62 random bits.
 * Because the high bits are a timestamp, UUIDv7 primary keys insert roughly
 * in order, avoiding the B-tree fragmentation and cold-page-insert cost that
 * random UUIDv4 keys cause under high insert rates. Unlike a {@code bigserial}
 * it does not leak row-count/volume and works without a shared sequence across
 * services. See ADR-30.
 *
 * <p>Every generator takes a {@link Clock} explicitly rather than calling
 * {@code Instant.now()} internally, so tests can control time and assert on
 * ordering deterministically.
 */
public final class Ids {

    private static final SecureRandom RANDOM = new SecureRandom();

    private Ids() {}

    /** Generates a UUIDv7 using the system clock. */
    public static UUID newId() {
        return newId(Clock.systemUTC());
    }

    /** Generates a UUIDv7 using the given clock (inject a fixed/controllable clock in tests). */
    public static UUID newId(Clock clock) {
        long unixMillis = clock.millis();

        byte[] randomBytes = new byte[10];
        RANDOM.nextBytes(randomBytes);

        long msb = (unixMillis & 0xFFFFFFFFFFFFL) << 16;
        msb |= (0x7L << 12); // version 7
        msb |= ((randomBytes[0] & 0xFF) << 4) & 0x0FFF; // 12 random bits, top nibble of ts kept clear
        msb |= (randomBytes[1] & 0x0F);

        long lsb = ((long) (randomBytes[2] & 0x3F) | 0x80) << 56; // variant 10
        lsb |= ((long) (randomBytes[3] & 0xFF)) << 48;
        lsb |= ((long) (randomBytes[4] & 0xFF)) << 40;
        lsb |= ((long) (randomBytes[5] & 0xFF)) << 32;
        lsb |= ((long) (randomBytes[6] & 0xFF)) << 24;
        lsb |= ((long) (randomBytes[7] & 0xFF)) << 16;
        lsb |= ((long) (randomBytes[8] & 0xFF)) << 8;
        lsb |= ((long) (randomBytes[9] & 0xFF));

        return new UUID(msb, lsb);
    }
}
