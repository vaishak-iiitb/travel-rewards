# Booking API (booking-service, :8082)

Everything here is simulated: the flights, the fares, the card tokens and the payments. No airline, GDS or card network is involved.

All `/api/bookings` endpoints need a **user access token** issued by rewards-service (`POST /api/auth/login` on :8081). Booking validates it locally: RS256, signed by the rewards user key (`user-jwt-public.pem` in `AUTH_KEYS_DIR`), `iss=travel-rewards`, `aud=travel-rewards-api`, `scope=user`. Flight search (`GET /api/flights/search`, see [booking-search.md](booking-search.md)) stays public.

JSON is snake_case. Errors are `application/problem+json` with an `error_code`. Money is integer paise, and 1 coin = Rs 1 = 100 paise.

## POST /api/bookings

Books seats in one fare bucket for 1-9 passengers. Part of the price can be paid with coins and the rest with a (simulated) card token.

Headers: `Authorization: Bearer <user token>`, `Idempotency-Key: <1-255 printable ASCII>` (required), `Content-Type: application/json`.

```json
{
  "fare_bucket_id": "01a26bdf-72b0-7351-86b6-bcdc1f465279",
  "coins_to_use": 263,
  "card_token": "tok_visa",
  "passengers": [
    {"first_name": "Asha", "last_name": "Rao", "dob": "1990-04-12", "gender": "F"},
    {"first_name": "Ravi", "last_name": "Rao", "dob": "1988-11-03", "gender": "M"}
  ]
}
```

- `total_paise = price_paise x passengers`, `cash_paise = total_paise - coins_to_use x 100`, so `total = cash + coins x 100` (also a CHECK constraint on `bookings`).
- `coins_to_use` defaults to 0 and can be at most `floor(total / 100)`.
- `card_token` is required when `cash_paise > 0`. It must look like `tok_...`; a card number is refused.
- The passenger list order is kept, and the first passenger is the lead. Names may contain letters (any script), spaces, `.`, `'` and `-`. `dob` must be in the past, and `gender` is `M`, `F` or `X`.

**202 Accepted.** The booking is recorded as `PENDING`, together with its passengers and the first saga row, in one transaction. The response carries `Location: /api/bookings/{id}` and `Idempotent-Replayed: false`.

```json
{"id":"01a26c01-3f87-7e9d-aaee-497675335461","status":"PENDING",
 "flight":{"fare_bucket_id":"01a26bdf-...","flight_no":"TR101","origin":"DEL","destination":"BOM",
           "departure_at":"2026-12-20T00:30:00Z","arrival_at":"2026-12-20T02:40:00Z","cabin":"ECONOMY","fare_class":"Q"},
 "passenger_count":2,"passengers":[{"first_name":"Asha","last_name":"Rao","dob":"1990-04-12","gender":"F"}, ...],
 "total_paise":910000,"coins_used":263,"cash_paise":883700,
 "created_at":"...","updated_at":"...","saga":{"state":"STARTED","attempt":0,"next_retry_at":"..."},"timeline":[]}
```

Seats, coins and payment are not touched yet: that is the saga's work, and you follow it with `GET /api/bookings/{id}`. The saga starts right after the 202 (or within `booking.saga.run-interval`, 1 s, if the kick-off pool is busy). It runs: hold seats -> reserve coins -> authorize the card -> **issue ticket (PNR)** -> commit coins -> capture payment. The booking then ends in one of two states:

- `CONFIRMED`: ticketed (`pnr` set, one ticket per passenger), coins redeemed and payment captured. A booking is never `CONFIRMED` before the coins are committed and the money captured.
- `FAILED` with a `failure_reason` such as `SOLD_OUT`, `INSUFFICIENT_COINS`, `PAYMENT_DECLINED: <code>` or `HOLD_EXPIRED`. Everything was undone: seats back, coins released, any authorization voided.

After the ticket is issued the saga never undoes it. If rewards or payment is down at that point, the booking stays `PENDING` (with a PNR) while the saga retries with backoff (capped at 5 min) until they come back. Each outcome is also published once, as `booking.confirmed` or `booking.failed`, on Kafka topic `booking.events.v1` (key: booking id, via the outbox; consumers dedupe by `event_id`).

**Retries.** Sending the same key with the same body returns the stored 202 with `Idempotent-Replayed: true` and the same `Location`. The replay is the same JSON value, though key order may differ, because it is stored as JSONB. Keys are scoped per user, and only successful responses are stored. If a request failed (for example with 409 `INSUFFICIENT_COINS`), a retry with the same key is evaluated afresh.

| Status | error_code | When |
|---|---|---|
| 400 | `IDEMPOTENCY_KEY_REQUIRED` / `IDEMPOTENCY_KEY_INVALID` | header missing, or not 1-255 printable ASCII |
| 401 | `UNAUTHENTICATED` | no or bad token, or rewards rejected the token during the coin pre-check |
| 404 | `FARE_NOT_FOUND` | no such fare bucket |
| 409 | `SOLD_OUT` | fewer seats left than passengers (advisory: the saga's hold is the real check) |
| 409 | `INSUFFICIENT_COINS` | `coins_to_use` > coins available in the wallet now (the detail says how many) |
| 409 | `IDEMPOTENCY_KEY_IN_PROGRESS` | only if the first request with this key is still running (normally the retry waits and replays) |
| 422 | `IDEMPOTENCY_KEY_REUSED` | same key, different body |
| 409 | `IDEMPOTENCY_KEY_EXPIRED` | the key was used for a booking more than 7 days ago and its stored response has been purged; no second booking is created. Use a new key |
| 422 | `FLIGHT_DEPARTED` | departure time has passed |
| 422 | `COINS_EXCEED_FARE` | coins worth more than the total |
| 422 | `CARD_TOKEN_REQUIRED` / `INVALID_CARD_TOKEN` / `PAN_NOT_ACCEPTED` | cash part with no token, a malformed token, or a card number |
| 422 | `VALIDATION_FAILED` | field errors, listed under `fields` (snake_case names) |
| 422 | `VELOCITY_CASH_LIMIT` | this one booking's card payment is above the whole per-day cash cap (S27); waiting will not help |
| 429 | `VELOCITY_TOO_MANY_CARDS` / `VELOCITY_CASH_LIMIT` | more than 3 different cards, or more than Rs 5,00,000 charged to cards, by this user in the last 24 h (S27, ADR-22 addendum). `Retry-After` is when enough of the window has passed. Only bookings with a cash part are checked; an accepted request's retry (same key) is replayed, never counted again |
| 429 | `RATE_LIMITED` | more than 10 bookings in a burst per user, refilling at 10/min (S25). `Retry-After` gives seconds. Checked before idempotency, so a retry must also wait |

**Rate limits (S25, ADR-22).** Per user: create-booking has a burst of 10 and refills at 10/min; the rest of `/api/**` has a burst of 120 and refills at 1200/min. Search is limited per client IP: a burst of 60, refilling at 600/min. A limited request gets 429 `RATE_LIMITED` with `Retry-After` (seconds) and `X-RateLimit-Remaining`. If Redis is down, every booking rule fails open and requests go through.

**The coin pre-check** asks rewards `GET /api/wallet`, forwarding the user's own token, with a 500 ms connect and 1.5 s read timeout. If rewards does not answer, the booking is accepted anyway, and the saga's coin reservation enforces the balance. A replay skips the pre-check. Details are in [docs/notes/api-idempotency.md](../notes/api-idempotency.md).

## POST /api/bookings/{id}/cancel

Cancels a `CONFIRMED` booking (S27). There is no body and no Idempotency-Key, because the call is idempotent by state. The answer is **202** with the booking, now `CANCELLING`. The saga then works through three steps, each retried until it succeeds:
1. It refunds the card payment in full.
2. It gives the coins back, into the lots they came from, with their original expiry.
3. It puts the seats back on sale.

The booking then becomes `CANCELLED`, and `booking.cancelled` is published on `booking.events.v1`. Cancelling a booking that is already `CANCELLING` or `CANCELLED` returns 202 with its current state. The policy is simulated and simple: a full refund at any time before departure, with no fees and no partial cancellation. See [docs/notes/cancellation.md](../notes/cancellation.md).

| Status | error_code | When |
|---|---|---|
| 404 | `BOOKING_NOT_FOUND` | no such booking for this user |
| 409 | `BOOKING_NOT_CANCELLABLE` | still `PENDING`, or `FAILED` |
| 409 | `BOOKING_DEPARTED` | the flight has departed |

## GET /api/bookings/{id}

Returns the booking with its passengers, the saga's state and the `timeline` (the saga step log, oldest first: `step`, `direction` FORWARD/COMPENSATE/CANCEL, `outcome`, `detail`, `at`). Only the owner can read it. Anyone else gets **404** `BOOKING_NOT_FOUND`, so the response does not reveal whether the booking exists.

## GET /api/bookings?limit=20&cursor=...

The caller's bookings, newest first, as `{items: [...], next_cursor}`. Each item has `id`, `status`, `pnr`, `flight_no`, `origin`, `destination`, `departure_at`, `passenger_count`, `total_paise`, `coins_used`, `cash_paise` and `created_at`. `limit` is 1-100 (400 `INVALID_LIMIT` otherwise). `next_cursor` is opaque; pass it back unchanged, and it is `null` on the last page. A cursor that was tampered with returns 400 `INVALID_CURSOR`.

## Try it

`scripts/demo-booking.sh` registers a user at rewards, earns coins through the spend simulator, searches, books with a retry, and shows the main errors. The expected output is in the note above.
