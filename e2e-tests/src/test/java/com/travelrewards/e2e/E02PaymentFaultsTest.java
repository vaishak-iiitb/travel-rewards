package com.travelrewards.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.travelrewards.e2e.support.Api;
import com.travelrewards.e2e.support.Wait;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

/** The payment simulator's chaos knobs against the real saga and its real HTTP client. */
class E02PaymentFaultsTest extends E2ETest {

    /**
     * Timeout after success: the authorization commits in the simulator, but its response is held
     * longer than booking's read timeout. Booking cannot tell whether it happened, so it retries with
     * the same Idempotency-Key and, once responses flow again, gets the stored result: one payment.
     */
    @Test
    void anAuthorizationWhoseResponseIsLostIsReplayedNotRepeated(TestInfo info) {
        Api.User user = api.newUser();
        UUID bucket = api.freshBucket(0);
        api.chaos(Map.of("drop_response_pct", 1.0, "drop_response_hold_ms", 4000));

        Api.Response created = api.book(user, key(), bucket, 1, 0, "tok_visa");
        UUID booking = id(created);
        Wait.until("authorization committed in the simulator", Duration.ofSeconds(30),
                () -> stack.paymentDb.scalar("SELECT COUNT(*) FROM payments WHERE merchant_ref = ?", booking.toString()) == 1);
        Wait.sleep(Duration.ofSeconds(3)); // at least one more timed-out retry
        api.chaosOff();

        JsonNode done = api.awaitOutcome(user, booking, OUTCOME);
        assertThat(status(done)).isEqualTo("CONFIRMED");
        assertThat(stack.paymentDb.scalar("SELECT COUNT(*) FROM payments WHERE merchant_ref = ?", booking.toString())).isEqualTo(1);
        assertThat(stack.paymentDb.scalar("SELECT COUNT(*) FROM idempotency_keys WHERE response_status IS NOT NULL")).isPositive();
        assertInvariants(info);
    }

    /** 60% of payment calls fail with 503 before any effect; retries (HTTP and saga) get every booking through once. */
    @Test
    void aFlakyGatewayIsRetriedToExactlyOnePaymentPerBooking(TestInfo info) {
        Api.User user = api.newUser();
        api.chaos(Map.of("error_pct", 0.6, "seed", 7));
        UUID[] bookings = new UUID[3];
        for (int i = 0; i < bookings.length; i++) {
            bookings[i] = id(api.book(user, key(), api.freshBucket(0), 1, 0, "tok_visa"));
        }
        for (UUID b : bookings) {
            assertThat(status(api.awaitOutcome(user, b, OUTCOME))).isEqualTo("CONFIRMED");
            assertThat(stack.paymentDb.scalar("SELECT COUNT(*) FROM payments WHERE merchant_ref = ? AND status = 'CAPTURED'",
                    b.toString())).isEqualTo(1);
        }
        assertInvariants(info);
    }

    /** The gateway declines at random (generic_decline): those bookings fail cleanly, the rest confirm. */
    @Test
    void randomDeclinesFailOnlyTheirOwnBookings(TestInfo info) {
        Api.User user = api.newUser();
        api.chaos(Map.of("decline_pct", 0.5, "seed", 11));
        int confirmed = 0;
        int declined = 0;
        for (int i = 0; i < 8; i++) {
            JsonNode done = api.awaitOutcome(user, id(api.book(user, key(), api.freshBucket(0), 1, 0, "tok_visa")), OUTCOME);
            if ("CONFIRMED".equals(status(done))) {
                confirmed++;
            } else {
                assertThat(done.path("failure_reason").asText()).isEqualTo("PAYMENT_DECLINED: generic_decline");
                declined++;
            }
        }
        assertThat(confirmed).as("some confirm").isPositive();
        assertThat(declined).as("some decline").isPositive();
        assertInvariants(info);
    }
}
