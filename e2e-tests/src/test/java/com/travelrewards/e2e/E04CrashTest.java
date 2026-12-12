package com.travelrewards.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.travelrewards.e2e.support.Api;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

/**
 * kill -9 of a service while a saga step is in flight. To hold a step in flight long enough to kill
 * at that exact point, the service it calls is frozen (SIGSTOP) or slowed (payment latency), and the
 * step log in booking_db says when the step has started.
 *
 * <p>Booking crashing mid-step must resume after restart and confirm (the step is replayed with the
 * same idempotency key). Rewards or payment crashing mid-step may legitimately end either way
 * (booking may give up before the service is back): the assertion there is that the outcome is
 * consistent everywhere, not which outcome it is.
 */
class E04CrashTest extends E2ETest {

    @Test
    void bookingKilledWhileReservingCoinsResumesAndConfirms(TestInfo info) {
        Api.User user = api.newUser();
        long balance = api.earn(user, 10, 401);
        stack.rewards.freeze();
        UUID b = id(api.book(user, key(), api.freshBucket(0), 1, Math.min(30, balance), "tok_visa"));
        api.awaitStepStarted(b, "RESERVE_COINS", Duration.ofSeconds(30));
        stack.booking.kill();
        stack.rewards.thaw(); // it now serves the request the dead booking sent
        stack.booking.start();
        assertThat(status(api.awaitOutcome(user, b, OUTCOME))).isEqualTo("CONFIRMED");
        assertInvariants(info);
    }

    @Test
    void bookingKilledWhileAuthorizingResumesAndConfirms(TestInfo info) {
        Api.User user = api.newUser();
        stack.payment.freeze();
        UUID b = id(api.book(user, key(), api.freshBucket(0), 2, 0, "tok_visa"));
        api.awaitStepStarted(b, "AUTHORIZE_PAYMENT", Duration.ofSeconds(30));
        stack.booking.kill();
        stack.payment.thaw();
        stack.booking.start();
        assertThat(status(api.awaitOutcome(user, b, OUTCOME))).isEqualTo("CONFIRMED");
        assertInvariants(info);
    }

    /** After the pivot: the ticket exists, the coins are being committed when booking dies. */
    @Test
    void bookingKilledAfterTheTicketWhileCommittingCoinsResumesAndConfirms(TestInfo info) {
        Api.User user = api.newUser();
        long balance = api.earn(user, 10, 403);
        api.chaos(Map.of("latency_ms", 1500)); // authorize takes 1.5 s: time to freeze rewards behind it
        UUID b = id(api.book(user, key(), api.freshBucket(0), 1, Math.min(30, balance), "tok_visa"));
        api.awaitStepStarted(b, "AUTHORIZE_PAYMENT", Duration.ofSeconds(30));
        stack.rewards.freeze();
        api.awaitStepStarted(b, "COMMIT_COINS", Duration.ofSeconds(30));
        assertThat(stack.bookingDb.scalar("SELECT COUNT(*) FROM tickets WHERE booking_id = ?", b)).isEqualTo(1);
        stack.booking.kill();
        stack.rewards.thaw();
        api.chaosOff();
        stack.booking.start();
        JsonNode done = api.awaitOutcome(user, b, OUTCOME);
        assertThat(status(done)).isEqualTo("CONFIRMED");
        assertInvariants(info);
    }

    /** Booking dies while payment is still working on the capture; the replayed capture finds it done. */
    @Test
    void bookingKilledMidCaptureResumesAndCapturesOnce(TestInfo info) {
        Api.User user = api.newUser();
        api.chaos(Map.of("latency_ms", 1500));
        UUID b = id(api.book(user, key(), api.freshBucket(0), 1, 0, "tok_visa"));
        api.awaitStepStarted(b, "CAPTURE_PAYMENT", Duration.ofSeconds(30));
        stack.booking.kill();
        api.chaosOff();
        stack.booking.start();
        assertThat(status(api.awaitOutcome(user, b, OUTCOME))).isEqualTo("CONFIRMED");
        assertThat(stack.paymentDb.scalar("SELECT COUNT(*) FROM payments WHERE merchant_ref = ? AND status = 'CAPTURED'",
                b.toString())).isEqualTo(1);
        assertInvariants(info);
    }

    @Test
    void rewardsKilledMidReserveEndsConsistently(TestInfo info) {
        Api.User user = api.newUser();
        long balance = api.earn(user, 10, 405);
        stack.rewards.freeze();
        UUID b = id(api.book(user, key(), api.freshBucket(0), 1, Math.min(30, balance), "tok_visa"));
        api.awaitStepStarted(b, "RESERVE_COINS", Duration.ofSeconds(30));
        stack.rewards.kill();
        stack.rewards.start();
        JsonNode done = api.awaitOutcome(user, b, OUTCOME);
        assertThat(status(done)).isIn("CONFIRMED", "FAILED");
        assertInvariants(info);
    }

    @Test
    void paymentKilledMidAuthorizeEndsConsistently(TestInfo info) {
        Api.User user = api.newUser();
        stack.payment.freeze();
        UUID b = id(api.book(user, key(), api.freshBucket(0), 1, 0, "tok_visa"));
        api.awaitStepStarted(b, "AUTHORIZE_PAYMENT", Duration.ofSeconds(30));
        stack.payment.kill();
        stack.payment.start();
        JsonNode done = api.awaitOutcome(user, b, OUTCOME);
        assertThat(status(done)).isIn("CONFIRMED", "FAILED");
        assertInvariants(info);
    }
}
