package com.travelrewards.booking.saga.steps;

import java.security.SecureRandom;
import java.util.function.Supplier;

/**
 * 6-character booking references in Crockford base32 (0-9, A-Z without I, L, O, U, so nobody reads
 * a 1 as an I or a 0 as an O on the phone). 32^6 is about 1.07 billion codes; random, so they do not
 * reveal how many bookings exist. Collisions are possible and handled by the caller (retry).
 */
public class PnrGenerator implements Supplier<String> {

    static final String ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";
    private final SecureRandom random = new SecureRandom();

    @Override
    public String get() {
        char[] c = new char[6];
        for (int i = 0; i < c.length; i++) {
            c[i] = ALPHABET.charAt(random.nextInt(ALPHABET.length()));
        }
        return new String(c);
    }
}
