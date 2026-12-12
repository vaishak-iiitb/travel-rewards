package com.travelrewards.e2e;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.travelrewards.e2e.support.Api;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Break-it for the checker itself: a checker that never fails proves nothing. Each test corrupts one
 * thing directly in a service's database, expects the checker to name it, and puts it back. Runs
 * last (alphabetical order); the report marks these rows as expected violations.
 */
class E99InvariantCheckerSelfTest extends E2ETest {

    static UUID booking;
    static UUID user;

    @BeforeAll
    static void oneConfirmedBookingWithCoinsAndCash() {
        Api.User u = api.newUser();
        long balance = api.earn(u, 5, 991);
        UUID b = UUID.fromString(api.book(u, UUID.randomUUID().toString(), api.freshBucket(0), 1, Math.min(10, balance), "tok_visa")
                .body().path("id").asText());
        api.awaitOutcome(u, b, OUTCOME);
        booking = b;
        user = u.id();
    }

    void expectViolation(String what, String messagePart) {
        assertThatThrownBy(() -> invariants.assertAll("E99 self-test: tampered " + what + " (violation expected)", Duration.ofSeconds(10)))
                .hasMessageContaining(messagePart);
    }

    @Test
    void aSeatCountThatDriftsIsCaught() {
        stack.bookingDb.update("UPDATE fare_buckets SET seats_available = seats_available - 1 WHERE id = (SELECT fare_bucket_id FROM bookings WHERE id = ?)", booking);
        try {
            expectViolation("inventory", "1 inventory");
        } finally {
            stack.bookingDb.update("UPDATE fare_buckets SET seats_available = seats_available + 1 WHERE id = (SELECT fare_bucket_id FROM bookings WHERE id = ?)", booking);
        }
    }

    @Test
    void aWalletThatDisagreesWithItsLotsAndLedgerIsCaught() {
        stack.rewardsDb.update("UPDATE coin_wallets SET available = available + 1 WHERE user_id = ?", user);
        try {
            expectViolation("wallet", "3 wallet");
        } finally {
            stack.rewardsDb.update("UPDATE coin_wallets SET available = available - 1 WHERE user_id = ?", user);
        }
    }

    @Test
    void aConfirmedBookingWhosePaymentWasNeverCapturedIsCaught() {
        stack.paymentDb.update("UPDATE payments SET status = 'AUTHORIZED', captured_at = NULL WHERE merchant_ref = ?", booking.toString());
        try {
            expectViolation("payment", "5 confirmed " + booking + " but payment");
        } finally {
            stack.paymentDb.update("UPDATE payments SET status = 'CAPTURED', captured_at = now() WHERE merchant_ref = ?", booking.toString());
        }
    }

    @Test
    void aSecondOutcomeEventIsCaught() {
        stack.bookingDb.update("""
                INSERT INTO outbox (event_id, topic, aggregate_type, aggregate_id, payload)
                SELECT gen_random_uuid(), topic, aggregate_type, aggregate_id, payload FROM outbox WHERE aggregate_id = ? LIMIT 1""",
                booking.toString());
        try {
            expectViolation("events", "has 2 outcome events");
        } finally {
            stack.bookingDb.update("DELETE FROM outbox WHERE id = (SELECT MAX(id) FROM outbox WHERE aggregate_id = ?)", booking.toString());
        }
    }
}
