package com.travelrewards.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.travelrewards.e2e.support.Api;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

/** The last seats and the last coins, fought over by concurrent requests through the real HTTP stack. */
class E05ContentionTest extends E2ETest {

    record Attempt(Api.User user, boolean coins, Api.Response created) {}

    /**
     * Three seats; ten simultaneous one-seat bookings. Five come from a user whose coins cover only
     * two of their coin payments, five from a user paying cash. Never more than three confirm, never
     * more than two with coins, and everything that lost (seats or coins) is given back.
     */
    @Test
    void tenBuyersForThreeSeatsWithCoinsForOnlyTwo(TestInfo info) throws Exception {
        Api.User coinUser = api.newUser();
        long balance = api.earn(coinUser, 15, 501);
        Api.User cashUser = api.newUser();
        UUID bucket = api.freshBucket(3);
        long coinsEach = Math.max(1, balance * 2 / 5); // two fit (0.8 x balance), three do not (1.2 x)

        int n = 10;
        CyclicBarrier barrier = new CyclicBarrier(n);
        ExecutorService pool = Executors.newFixedThreadPool(n);
        List<Future<Attempt>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < n; i++) {
                boolean coins = i % 2 == 0;
                Api.User u = coins ? coinUser : cashUser;
                futures.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return new Attempt(u, coins, api.book(u, key(), bucket, 1, coins ? coinsEach : 0, "tok_visa"));
                }));
            }
            int confirmed = 0;
            int confirmedWithCoins = 0;
            for (Future<Attempt> f : futures) {
                Attempt a = f.get(60, TimeUnit.SECONDS);
                if (a.created.status() == 409) {
                    assertThat(a.created.errorCode()).isIn("SOLD_OUT", "INSUFFICIENT_COINS"); // advisory pre-checks
                    continue;
                }
                assertThat(a.created.status()).isEqualTo(202);
                JsonNode done = api.awaitOutcome(a.user, id(a.created), OUTCOME);
                if ("CONFIRMED".equals(status(done))) {
                    confirmed++;
                    confirmedWithCoins += a.coins ? 1 : 0;
                } else {
                    assertThat(done.path("failure_reason").asText()).isIn("SOLD_OUT", "INSUFFICIENT_COINS");
                }
            }
            assertThat(confirmed).isBetween(1, 3);
            assertThat(confirmedWithCoins).isLessThanOrEqualTo(2);
            assertThat(stack.bookingDb.scalar("SELECT seats_available FROM fare_buckets WHERE id = ?", bucket)).isEqualTo(3 - confirmed);
            assertThat(api.wallet(coinUser)).isEqualTo(new Api.Wallet(balance - confirmedWithCoins * coinsEach, 0));
        } finally {
            pool.shutdownNow();
        }
        assertInvariants(info);
    }
}
