package com.travelrewards.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.travelrewards.e2e.support.Api;
import com.travelrewards.e2e.support.Wait;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

/** A whole dependency gone for a while. */
class E03OutageTest extends E2ETest {

    /**
     * Rewards is down. A cash-only booking does not need it and confirms. A booking with coins is
     * accepted (the pre-check fails open), cannot reserve, gives up, and cannot even release while
     * rewards is down: it waits in compensation, PENDING, until rewards is back, then ends FAILED
     * with nothing left behind (release-by-ref also tombstones the ref against a late reserve).
     */
    @Test
    void withRewardsDownCashBookingsConfirmAndCoinBookingsFailCleanlyOnceItReturns(TestInfo info) {
        Api.User user = api.newUser();
        long balance = api.earn(user, 10, 301);
        stack.rewards.kill();
        try {
            JsonNode cash = api.awaitOutcome(user, id(api.book(user, key(), api.freshBucket(0), 1, 0, "tok_visa")), OUTCOME);
            assertThat(status(cash)).isEqualTo("CONFIRMED");

            Api.Response withCoins = api.book(user, key(), api.freshBucket(0), 1, Math.min(10, balance), "tok_visa");
            assertThat(withCoins.status()).as("pre-check fails open").isEqualTo(202);
            UUID b = id(withCoins);
            Wait.until("coin step given up, compensating", Duration.ofSeconds(60), () -> stack.bookingDb.scalar(
                    "SELECT COUNT(*) FROM saga_instances WHERE booking_id = ? AND state = 'COMPENSATING_COINS'", b) == 1);
            Wait.sleep(Duration.ofSeconds(2));
            assertThat(status(api.booking(user, b))).isEqualTo("PENDING");
        } finally {
            stack.rewards.start();
        }
        assertInvariants(info);
        assertThat(api.wallet(user)).isEqualTo(new Api.Wallet(balance, 0));
    }

    /**
     * Kafka is not on the booking path: bookings confirm while the broker is frozen. Their outcome
     * events wait in the outbox and go out once it is back, so nothing is lost.
     */
    @Test
    void withKafkaFrozenBookingsStillConfirmAndTheirEventsAreSentAfterwards(TestInfo info) {
        Api.User user = api.newUser();
        long balance = api.earn(user, 10, 302);
        stack.pauseKafka();
        UUID b;
        try {
            b = id(api.book(user, key(), api.freshBucket(0), 1, Math.min(20, balance), "tok_visa"));
            assertThat(status(api.awaitOutcome(user, b, OUTCOME))).isEqualTo("CONFIRMED");
            Wait.sleep(Duration.ofSeconds(2));
            assertThat(stack.bookingDb.scalar("SELECT COUNT(*) FROM outbox WHERE aggregate_id = ? AND published_at IS NULL",
                    b.toString())).as("event waits in the outbox").isEqualTo(1);
        } finally {
            stack.unpauseKafka();
        }
        UUID booking = b;
        Wait.until("booking event published after Kafka returns", Duration.ofSeconds(90), () -> stack.bookingDb.scalar(
                "SELECT COUNT(*) FROM outbox WHERE aggregate_id = ? AND published_at IS NOT NULL", booking.toString()) == 1);
        assertInvariants(info);
    }
}
