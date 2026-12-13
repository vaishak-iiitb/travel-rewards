package com.travelrewards.booking.bookings;

import com.travelrewards.commons.error.TooManyRequestsException;
import com.travelrewards.commons.error.ValidationException;
import com.travelrewards.commons.ratelimit.SlidingWindowLimiter;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.UUID;

/**
 * Velocity rules on new bookings (S27 stretch, ADR-22 addendum), per user over a rolling window:
 * <ul>
 *   <li><b>distinct cards</b>: at most N different card tokens. Many cards in a short time is the
 *       classic card-testing pattern; reusing a card is free.</li>
 *   <li><b>cash</b>: at most this many paise charged to cards in total. Counted per Idempotency-Key, so
 *       a retried request never counts twice.</li>
 * </ul>
 * Only bookings with a cash part are checked (coins-only bookings use no card). The token bucket on
 * POST /api/bookings limits the request <i>rate</i>; these limit <i>what</i> is being spent.
 *
 * <p>Checked before the booking is written, after the cheap validations, so a 4xx for a bad request
 * never uses up the window. An attempt that passes is counted even if the saga later fails (for
 * example a decline): for card testing, attempts are exactly what should count.
 *
 * <p>Fails open when Redis is unavailable: these are risk controls, not invariants. The gateway
 * authorization (simulated) still has to succeed, and seats, coins and money are guarded by the
 * database. Simulated: no real fraud scoring, card network or issuer signal is involved.
 */
public class VelocityRules {

    public static final String CARDS_RULE = "booking-distinct-cards";
    public static final String CASH_RULE = "booking-cash";

    public record Settings(int maxDistinctCards, long maxCashPaise, Duration window) {}

    private final SlidingWindowLimiter limiter;
    private final Settings settings;

    public VelocityRules(SlidingWindowLimiter limiter, Settings settings) {
        this.limiter = limiter;
        this.settings = settings;
    }

    public void check(UUID userId, String idempotencyKey, String cardToken, long cashPaise) {
        if (cashPaise <= 0 || cardToken == null || idempotencyKey == null || idempotencyKey.isBlank()) {
            return; // nothing charged to a card, or the executor rejects the missing key anyway
        }
        SlidingWindowLimiter.Decision cards = limiter.tryRecord(CARDS_RULE, "vel:booking:cards:" + userId,
                sha256(cardToken), 1, settings.maxDistinctCards(), settings.window(), true);
        if (!cards.allowed()) {
            throw new TooManyRequestsException("VELOCITY_TOO_MANY_CARDS", "At most " + settings.maxDistinctCards()
                    + " different cards can be used in " + human(settings.window()), cards.retryAfter().orElse(null));
        }
        SlidingWindowLimiter.Decision cash = limiter.tryRecord(CASH_RULE, "vel:booking:cash:" + userId,
                idempotencyKey, cashPaise, settings.maxCashPaise(), settings.window(), true);
        if (cash.neverFits()) {
            throw new ValidationException("VELOCITY_CASH_LIMIT", "A card payment of " + cashPaise
                    + " paise is above the limit of " + settings.maxCashPaise() + " paise per " + human(settings.window()));
        }
        if (!cash.allowed()) {
            throw new TooManyRequestsException("VELOCITY_CASH_LIMIT", "At most " + settings.maxCashPaise()
                    + " paise can be charged to cards in " + human(settings.window()), cash.retryAfter().orElse(null));
        }
    }

    /** The token itself never goes to Redis. */
    static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String human(Duration d) {
        return d.toHours() > 0 && d.toMinutesPart() == 0 ? d.toHours() + " h" : d.toMinutes() + " min";
    }
}
