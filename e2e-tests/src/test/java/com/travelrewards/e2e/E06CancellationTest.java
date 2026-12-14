package com.travelrewards.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.travelrewards.e2e.support.Api;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

/** S27: cancelling a confirmed booking across the three real services, with and without a crash. */
class E06CancellationTest extends E2ETest {

    @Test
    void cancellingAConfirmedBookingRefundsCoinsAndCashAndPutsTheSeatsBack(TestInfo info) {
        Api.User user = api.newUser();
        long balance = api.earn(user, 10, 601);
        UUID bucket = api.freshBucket(0);
        long seats = stack.bookingDb.scalar("SELECT seats_available FROM fare_buckets WHERE id = ?", bucket);
        long coins = Math.min(40, balance);
        UUID b = id(api.book(user, key(), bucket, 2, coins, "tok_visa"));
        assertThat(status(api.awaitOutcome(user, b, OUTCOME))).isEqualTo("CONFIRMED");
        assertThat(api.wallet(user)).isEqualTo(new Api.Wallet(balance - coins, 0));

        Api.Response cancel = api.cancel(user, b);
        assertThat(cancel.status()).isEqualTo(202);
        assertThat(cancel.body().path("status").asText()).isIn("CANCELLING", "CANCELLED");
        JsonNode done = api.awaitStatus(user, b, "CANCELLED", OUTCOME);

        assertThat(done.path("saga").path("state").asText()).isEqualTo("CANCELLED");
        assertThat(api.wallet(user)).isEqualTo(new Api.Wallet(balance, 0));
        assertThat(stack.bookingDb.scalar("SELECT seats_available FROM fare_buckets WHERE id = ?", bucket)).isEqualTo(seats);
        assertThat(stack.paymentDb.scalar("SELECT COUNT(*) FROM payments WHERE merchant_ref = ? AND status = 'REFUNDED'", b.toString()))
                .isEqualTo(1);
        assertThat(api.cancel(user, b).status()).as("cancelling again is a no-op").isEqualTo(202);
        assertInvariants(info);
    }

    @Test
    void bookingKilledWhileRefundingThePaymentResumesAndRefundsOnce(TestInfo info) {
        Api.User user = api.newUser();
        long balance = api.earn(user, 10, 602);
        long coins = Math.min(20, balance);
        UUID b = id(api.book(user, key(), api.freshBucket(0), 1, coins, "tok_visa"));
        assertThat(status(api.awaitOutcome(user, b, OUTCOME))).isEqualTo("CONFIRMED");

        stack.payment.freeze();
        assertThat(api.cancel(user, b).status()).isEqualTo(202);
        api.awaitStepStarted(b, "REFUND_PAYMENT", Duration.ofSeconds(30));
        stack.booking.kill();
        stack.payment.thaw(); // it now serves the refund the dead booking sent
        stack.booking.start();

        api.awaitStatus(user, b, "CANCELLED", OUTCOME);
        assertThat(api.wallet(user)).isEqualTo(new Api.Wallet(balance, 0));
        assertInvariants(info);
    }
}
