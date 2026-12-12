package com.travelrewards.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.travelrewards.e2e.support.Api;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

/** The two ordinary endings, across the three real services. */
class E01HappyPathTest extends E2ETest {

    @Test
    void coinsPlusCardEndsConfirmedWithCoinsRedeemedAndMoneyCaptured(TestInfo info) {
        Api.User user = api.newUser();
        long balance = api.earn(user, 20, 101);
        UUID bucket = api.freshBucket(0);
        long coins = Math.min(balance / 2, api.pricePaise(bucket) * 2 / 100);
        String key = key();

        Api.Response created = api.book(user, key, bucket, 2, coins, "tok_visa");
        assertThat(created.status()).isEqualTo(202);
        Api.Response replay = api.book(user, key, bucket, 2, coins, "tok_visa");
        assertThat(id(replay)).as("same key, same booking").isEqualTo(id(created));

        JsonNode done = api.awaitOutcome(user, id(created), OUTCOME);
        assertThat(status(done)).isEqualTo("CONFIRMED");
        assertThat(done.path("pnr").asText()).matches("[0-9A-HJKMNP-TV-Z]{6}");
        assertThat(api.wallet(user)).isEqualTo(new Api.Wallet(balance - coins, 0));
        assertInvariants(info);
    }

    @Test
    void aDeclinedCardEndsFailedWithSeatsAndCoinsGivenBack(TestInfo info) {
        Api.User user = api.newUser();
        long balance = api.earn(user, 10, 102);
        UUID bucket = api.freshBucket(0);
        long seats = stack.bookingDb.scalar("SELECT seats_available FROM fare_buckets WHERE id = ?", bucket);

        Api.Response created = api.book(user, key(), bucket, 1, Math.min(50, balance), "tok_decline_insufficient_funds");
        JsonNode done = api.awaitOutcome(user, id(created), OUTCOME);

        assertThat(status(done)).isEqualTo("FAILED");
        assertThat(done.path("failure_reason").asText()).isEqualTo("PAYMENT_DECLINED: insufficient_funds");
        assertThat(api.wallet(user)).isEqualTo(new Api.Wallet(balance, 0));
        assertThat(stack.bookingDb.scalar("SELECT seats_available FROM fare_buckets WHERE id = ?", bucket)).isEqualTo(seats);
        assertInvariants(info);
    }

    @Test
    void moreCoinsThanTheWalletHoldsIsRefusedUpFrontOrFailsCleanly(TestInfo info) {
        Api.User user = api.newUser();
        long balance = api.earn(user, 5, 103);
        UUID bucket = api.freshBucket(0);
        Api.Response created = api.book(user, key(), bucket, 1, balance + 1, "tok_visa");
        if (created.status() == 409) {
            assertThat(created.errorCode()).isEqualTo("INSUFFICIENT_COINS"); // the advisory pre-check
        } else {
            JsonNode done = api.awaitOutcome(user, id(created), OUTCOME);  // rewards' reservation is the real check
            assertThat(done.path("failure_reason").asText()).isEqualTo("INSUFFICIENT_COINS");
        }
        assertThat(api.wallet(user)).isEqualTo(new Api.Wallet(balance, 0));
        assertInvariants(info);
    }
}
