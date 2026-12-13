# Create-booking API and idempotency (S18)

`POST /api/bookings` is the first endpoint where a client retry can cost a user real-looking money twice: a second booking means a second hold, a second coin reservation and a second card authorization. This note covers how one Idempotency-Key gives one booking, what "accepted" means before the saga exists, and how booking trusts a token it did not issue. Endpoint reference: [docs/api/booking.md](../api/booking.md). The shared mechanism (`IdempotentExecutor`) is described in [rest-api-design.md](rest-api-design.md).

## Accepted, then asynchronous (202)

Booking a flight here means holding a seat, reserving coins at rewards, authorizing a card at the payment simulator, issuing a ticket, then committing coins and capturing payment. That is three services and several seconds in the worst case, with timeouts and retries in between. Holding an HTTP request open for all of it would tie the client's fate to the slowest hop: if the client times out, it cannot tell whether it booked.

So the request only records **intent**. In one local transaction it writes:
- the `bookings` row (PENDING, with the coin/cash split and the idempotency key);
- the `passengers` rows (ordered, via `seq`);
- the `saga_instances` row (state `STARTED`, `next_retry_at = now`). Its `context` JSONB carries what the saga needs (user id, bucket, quantity, coins, cash, card token) so the saga never has to re-read the request.

It returns 202 with `Location: /api/bookings/{id}`. The saga (S19-S21) picks the row up and moves it to CONFIRMED or FAILED. The client polls `GET /api/bookings/{id}`, whose `timeline` shows each step as it happens.

## One key, one booking

`IdempotentExecutor` (commons, ADR-20) writes the key row, the business effect and the stored response in one transaction. The scope is `user:<id>`, so two users can never collide on a key. The request hash covers `{op: "create-booking", body}`.

| Situation | Result |
|---|---|
| Same key, same body, first one finished | 202 replayed with `Idempotent-Replayed: true`, same body and same `Location` |
| Same key, different body | 422 `IDEMPOTENCY_KEY_REUSED`; nothing written |
| Same key, concurrent | The later requests block on the `idempotency_keys` primary key until the first commits, then replay. Tested with 8 threads behind a barrier: one booking, one `Idempotent-Replayed: false`, seven `true`. |
| First request failed (422/409/500) | Nothing stored, including the key row, so a retry runs again |

The `UNIQUE (user_id, idempotency_key)` on `bookings` is a backstop that never fires while the executor is in place. Break-it: calling `BookingService.create` directly turned 7 of the 8 concurrent requests into 500s from that constraint, so the test failed. Without the constraint they would have been 7 duplicate bookings.

**Atomicity test.** A trigger that makes the `saga_instances` insert raise leaves no booking, no passengers and no key row behind. Removing the trigger and retrying with the same key gives a fresh 202. A booking can therefore never exist without the saga row that will finish it, which is the "no orphan" half of invariant 5, starting at the front door.

## The coin pre-check, and why it sits outside the transaction

Asking for more coins than the wallet holds should fail at once with a clear message, rather than 30 seconds later as a FAILED booking. Only rewards knows the balance, though, and a remote call does not belong inside the executor's database transaction. A slow rewards would hold a booking DB connection, and the effect could not be rolled back anyway.

So the controller does this:
1. `executor.isCompleted(scope, key)`: has this key already succeeded? If so, skip the checks. A replay must return the original 202 even if the coins have been spent since; otherwise "retry" could turn a success into a 409. The test covers this: the wallet drops to 0 between the two calls, the replay is still 202, and the wallet was asked once.
2. Otherwise, quote the fare (exists, not departed, seats, coins <= total, card token present if there is cash). Then call rewards `GET /api/wallet` with the user's own token (500 ms connect, 1.5 s read).
3. Run the executor. Inside it, the quote is recomputed against the database at commit time.

The race between steps 1 and 3 is harmless: the executor still decides.

**The pre-check fails open.** If rewards times out, errors or is down, the booking is accepted, a counter (`booking.rewards.wallet.unavailable`) is incremented, and a warning is logged. The pre-check is advisory. The saga's coin reservation (a TCC reserve at rewards, S20/S21) is what actually prevents spending coins twice. If that reservation fails, the booking ends FAILED with a reason. Failing closed would make booking only as available as rewards, for a check that is not the safety mechanism.

**A 401 from rewards is different.** It fails the booking request with 401. Booking validates tokens itself (below) but cannot see rewards' logout denylist. Rewards can, so if it rejects the token, the user has logged out and booking agrees.

## Trusting a token booking did not issue

Rewards signs user tokens with RS256. Booking holds only the public key (`user-jwt-public.pem`, written by `make keys`) and validates locally: signature, `exp` with zero skew against the injected clock, `iss`, `aud`, and `scope=user`. Validation needs no call to rewards, so search and booking reads keep working while rewards is down.

The cost is revocation. A token revoked by logout stays valid at booking until it expires, at most 15 minutes. Coin bookings narrow this, because rewards re-checks the token. A cash-only booking with a revoked token is accepted. This is listed under known issues. The fix would be to share the denylist (booking reading rewards' Redis keys) or to use shorter tokens. Both were rejected for now: the first couples booking to rewards' storage layout, and the second costs more refresh traffic.

The user id always comes from the token's `sub`, never from the path or body. `GET /api/bookings/{id}` filters on `user_id`, so another user's booking is a 404 `BOOKING_NOT_FOUND`, the same response as for a booking that does not exist.

## Two fixes this session found

- `RequestHasher` could not hash `java.time` values. Its hand-built ObjectMapper had no JavaTimeModule, so the first request carrying a date (passenger `dob`) would have been a 500. This is fixed in commons with a regression test (`e8fa4b5`).
- Passengers came back in random order. They were ordered by id, but UUIDv7 ids generated within the same millisecond are random. V004 adds `passengers.seq` with `UNIQUE (booking_id, seq)`.

## Demo

`scripts/demo-booking.sh`, run 2026-12-13 against the Compose stack with rewards (:8081) and booking (:8082) started from the jars. The output is abridged; ids and dates differ per run.

```
== Register, log in, and earn coins from 20 simulated card transactions
user_id=01a26c01-216a-70f6-a931-e62aff3d8523 available_coins=263
== Search DEL -> BOM a week from today (public, no token)
{"flight_no":"TR101","departure_at":"2026-12-20T00:30:00Z","cheapest":{"fare_class":"Q","price_paise":455000,...}}
== Book 2 seats paying 263 coins + the rest by (simulated) card, then retry with the same key
-- first
HTTP/1.1 202
Idempotent-Replayed: false
Location: /api/bookings/01a26c01-3f87-7e9d-aaee-497675335461
{"id":"01a26c01-...","status":"PENDING","total_paise":910000,"coins_used":263,"cash_paise":883700,"saga":"STARTED"}
-- retry
HTTP/1.1 202
Idempotent-Replayed: true
Location: /api/bookings/01a26c01-3f87-7e9d-aaee-497675335461
{"id":"01a26c01-...","status":"PENDING","total_paise":910000,"coins_used":263,"cash_paise":883700,"saga":"STARTED"}
== Errors are problem+json with an error_code
-- same key, different body:            {"status":422,"error_code":"IDEMPOTENCY_KEY_REUSED"}
-- more coins than the wallet holds:     {"status":409,"error_code":"INSUFFICIENT_COINS","detail":"You have 263 coins available; this booking asks for 264"}
-- no token:                             {"status":401,"error_code":"UNAUTHENTICATED"}
```

The first version of the script read the balance as soon as it was above zero, while the consumer was still crediting. The "too many coins" request (175, against a reading of 174) was then genuinely affordable, because the wallet had reached 263, and it was accepted. The service was right; the script now waits for the balance to stop changing.

## Design choices and trade-offs

- **202 plus polling, not a synchronous 201.** The client's connection is never part of the saga's correctness. The cost is a second call, or polling, to learn the outcome. Push (webhooks or SSE) can come later, and the timeline already holds what such a stream would send.
- **Idempotency through the shared executor, with the DB unique key as a backstop.** Using the executor replays the exact stored response. Relying on `UNIQUE (user_id, idempotency_key)` alone would need a hand-written "find and re-render" path, and it would not detect "same key, different body".
- **The replay returns the original 202, even after the booking has moved on.** The stored body says PENDING even if the booking has since been CONFIRMED. A retry is a question about the request, not about the booking. The current state is one GET away, and the `Location` header points at it.
- **Only successes are stored.** A 409 `INSUFFICIENT_COINS` is not remembered, so the same key works after the user earns more. Stripe also stores errors that occur once execution has started. Not storing them is friendlier for business errors, at the cost of a retry possibly getting a different answer, which is acceptable because no effect happened.
- **The pre-check fails open.** This is covered above: availability wins, and the saga enforces the balance.
- **The quote is recomputed inside the transaction.** The pre-transaction quote exists only to fail fast. The one stored is computed in the same transaction as the insert, against the current price and seat count. Seats are still only advisory until the hold (S16) takes them.
- **Booking reads the wallet, not a cached balance.** A cache or a Kafka-fed copy of balances would avoid the call, but it would be stale exactly when it matters, for example just after a redemption.
- **Copying rather than sharing `ProblemAuthHandlers`.** Each service owns its web layer. Moving the class into commons would pull spring-security-web into the shared library for about 60 lines.

## Addendum: key retention (after S35)
The keys used to be kept forever. Now `IdempotencyService.purgeCompletedBefore` deletes COMPLETED rows older than 7 days, in batches of 1,000, and each service runs `IdempotencyKeyCleanup` nightly.
- **Why 7 days, not the blueprint's 24-72 h.** Nothing is gained by cutting it fine. The table is small, and a longer window only means a late retry still replays. The real constraint is the other way round: retention must exceed every retry horizon. The saga's is short (15 min before the pivot), and after the pivot it relies on state, not keys.
- **What a purged key means.** A retry with it is a new request. That is safe only because the business data refuses a repeat:
  - booking: `UNIQUE (user_id, idempotency_key)`, giving 409 `IDEMPOTENCY_KEY_EXPIRED`;
  - rewards: one reservation per `booking_ref`;
  - payment: capture and void are no-ops in their end states.
- **Race with the purge.** `begin` loses the insert, and the row is deleted before it can be read. `begin` simply tries once more; before, this path threw.
- **Break-it.** Without the `status = 'COMPLETED'` filter, an IN_PROGRESS key was deleted too (6 rows, not 5). Without the duplicate-key mapping, a late retry got a 500.

