# Rewards service API (v1)

Base URL (local): `http://localhost:8081`. The OpenAPI document is generated from the code at `/v3/api-docs`. Swagger UI is at `/swagger-ui.html`. A Bruno collection is in `docs/api/bruno/rewards/`.

Everything here is simulated: card transactions come from the spend simulator, and coins have no cash value.

## Conventions

| Topic | Rule |
|---|---|
| JSON | snake_case. A field whose value is null is omitted, except `next_cursor`, which is always present. |
| Amounts | Coins are whole numbers (`long`). Card amounts are integer paise (`amount_paise`). There are no floats anywhere. |
| Times | ISO-8601 UTC instants (`2026-06-15T10:00:00Z`). |
| IDs | UUIDv7 strings. |
| Auth | `Authorization: Bearer <jwt>`. User tokens (RS256, 15 min, scope `user`) are for `/api/**`. Service tokens (signed with the service key, scope `rewards:reserve`) are for `/internal/**`. Neither kind is accepted on the other's routes. |
| Errors | RFC 7807 `application/problem+json`: `type`, `title`, `status`, `detail`, `error_code`. Validation errors add `fields` (`{field: message}`). |
| Pagination | Keyset cursors: send the opaque `next_cursor` back as `?cursor=`. `limit` is 1-100 (default 20). Treat a cursor as opaque text; never build one yourself. |
| Rate limits (S25) | Login: a burst of 10 per client IP, refilling at 10/min. Register: a burst of 5 per IP, refilling at 5/min. The rest of `/api/**`: a burst of 120 per user, refilling at 1200/min. `/internal/**` is not limited. A limited request gets 429 `RATE_LIMITED` with `Retry-After` (seconds). Login and register **fail closed**: with Redis down they answer 503 `RATE_LIMITER_UNAVAILABLE` (`Retry-After: 1`). Other routes fail open. See ADR-22. |
| Idempotency | Every `POST /internal/**` needs an `Idempotency-Key` header (1-255 printable ASCII). See below. |

## Auth (S12)

| Method and path | Auth | Body | Success | Errors |
|---|---|---|---|---|
| `POST /api/auth/register` | none | `{email, password}`. password: 10-128 characters | 201 `{user_id}` | 409 `EMAIL_TAKEN`; 422 `VALIDATION_FAILED` |
| `POST /api/auth/login` | none | `{email, password}` | 200 `{access_token, token_type:"Bearer", expires_in, refresh_token, user_id}` | 401 `INVALID_CREDENTIALS` (the same answer for an unknown email and a wrong password) |
| `POST /api/auth/refresh` | none | `{refresh_token}` | 200, same shape as login. The old refresh token is now spent. | 401 `INVALID_REFRESH_TOKEN`. Reusing a spent token also revokes its whole family. |
| `POST /api/auth/logout` | user | `{refresh_token}` (optional) | 204. The access token is denylisted and the refresh family revoked. | 401 |
| `GET /api/me` | user | | 200 `{user_id, email, status}` | 401 |
| `GET /api/users/{id}` | user | | 200 for your own id | 404 for any other id. It is never 403, so the API does not reveal which ids exist. |

## The caller's rewards (S13)

Every route reads the user from the token's `sub` claim. None of them takes a user id, so there is no other user's data to ask for.

### `GET /api/wallet`
```json
{"user_id":"…","available":263,"reserved":0,"total":263,
 "expiring_soon_coins":0,"expiring_soon_before":"2027-01-11T18:40:55Z","as_of":"2026-12-12T18:40:55Z"}
```
- `available`: coins you can spend now.
- `reserved`: coins held for pending bookings.
- `total` = `available` + `reserved`.
- `expiring_soon_coins`: coins in lots that are still valid now but expire within 30 days. A user with no activity gets zeros, not 404.

### `GET /api/wallet/lots?include_empty=false&limit=100`
This returns the coin lots in FEFO order (earliest expiry first), which is the order a redemption consumes them:
`[{lot_id, original, remaining, earned_at, expires_at, expired}]`. `limit` is 1-500.

### `GET /api/ledger/statement?cursor=&limit=20`
Every posting to the caller's coin account, newest first:
```json
{"items":[{"entry_id":981,"journal_id":"…","type":"REDEEM","reference":"demo-booking-1797100855",
           "coins_delta":-10,"posted_at":"…"}],
 "next_cursor":"djF8ZXw5ODE"}
```
- `type` is one of `EARN`, `REDEEM`, `EXPIRE`, `CLAWBACK`.
- `coins_delta` is positive for coins in and negative for coins out.
- `reference` is the business id: the card transaction's external id, or the booking ref.

### `GET /api/transactions?cursor=&limit=20`
Simulated card transactions, newest first by authorization time:
`{items:[{transaction_id, external_txn_id, merchant_name, mcc, category, amount_paise, currency, status, authorized_at, cleared_at, coins_earned}], next_cursor}`.

`status` is one of `AUTHORIZED`, `CLEARED`, `REVERSED` or `REFUNDED`. `coins_earned` is the sum of the transaction's earn decisions. A refund's clawback appears in the statement, not here.

## Internal: coin reservations for the booking saga (S13)

These routes take service tokens only, with scope `rewards:reserve`. A user token gets 401. A service token without that scope gets 403.

| Method and path | Body | Success | Errors |
|---|---|---|---|
| `POST /internal/reservations` | `{user_id, amount, booking_ref, ttl_seconds?}`. `amount` is 1..100,000,000. `booking_ref` matches `[A-Za-z0-9._:-]{1,100}`. `ttl_seconds` is 30..3600 (default 900). | 201 `{reservation_id, user_id, booking_ref, amount, status:"RESERVED", expires_at}` | 404 `NOT_FOUND` (unknown user); 409 `INSUFFICIENT_BALANCE`; 409 `BOOKING_REF_CONFLICT` (the ref was already used with a different user or amount); 409 `BOOKING_REF_RELEASED` (the ref was released before any reservation existed, S20); 422 `VALIDATION_FAILED` |
| `POST /internal/reservations/{id}/commit` | none | 200 with the reservation, `status:"COMMITTED"`. Committing an already-committed reservation returns it unchanged. | 404; 409 `RESERVATION_NOT_COMMITTABLE` (released or expired); 409 `RESERVATION_EXPIRED` (past `expires_at`, sweeper not yet run) |
| `POST /internal/reservations/{id}/release` | none | 200 with the reservation, `status:"RELEASED"`. Releasing an already-released **or expired** reservation returns it unchanged (since S20: an expired reservation's coins are already back). | 404; 409 `RESERVATION_NOT_RELEASABLE` (already committed) |
| `POST /internal/reservations/release-by-booking-ref` (S20) | `{booking_ref}` | 200 `{booking_ref, outcome, reservation?}`. `outcome` is `RELEASED` (released now), `ALREADY_RELEASED` (already released or expired) or `NOTHING_TO_RELEASE`. In the last case no reservation exists, and a tombstone now refuses a later reserve for that ref with 409 `BOOKING_REF_RELEASED`. This is saga compensation for a reserve call whose outcome was never learned. Reserve and this call take the same per-ref advisory lock, so a late reserve either lands first and is released, or is refused. | 409 `RESERVATION_NOT_RELEASABLE` (committed) |
| `POST /internal/reservations/refund-by-booking-ref` (S27) | `{booking_ref}` | 200 `{booking_ref, outcome, reservation}`. `outcome` is `REFUNDED` or `ALREADY_REFUNDED`. A committed redemption is reversed when its booking is cancelled: a `REDEEM_REFUND` journal (keyed by the ref), the exact lots restored with their original expiry, and the coins available again. | 404 `RESERVATION_NOT_FOUND`; 409 `RESERVATION_NOT_REFUNDABLE` (not committed) |
| `GET /internal/reservations/{id}` | | 200 with the reservation | 404 |

### Idempotency-Key (ADR-20)

- **Scope.** A key belongs to the calling service (the token's `sub`), so two services cannot collide on one.
- **Same key and same request.** The first call commits its effect and its response together. Later calls replay that stored response with the same status and the header `Idempotent-Replayed: true`. A replay does not recompute anything; for example, `expires_at` keeps its first value.
- **Same key, different request.** The call gets 422 `IDEMPOTENCY_KEY_REUSED`. The hash covers the operation, the path ids and the body.
- **Concurrent calls with one key.** The later calls wait for the first one to finish, then replay its answer. The effect happens once.
- **Business errors are not stored.** A 409 `INSUFFICIENT_BALANCE` leaves no key behind, so a retry is evaluated again against the current balance.
- **No key, or a malformed one.** The call gets 400 `IDEMPOTENCY_KEY_REQUIRED` or 400 `IDEMPOTENCY_KEY_INVALID`.
- **Replayed bodies.** A replayed body is the same JSON value as the original, but the key order may differ because it is stored as Postgres `jsonb`.

`booking_ref` is a second, natural key: whatever Idempotency-Key is sent, one booking gets at most one reservation.

## Error codes

| Status | `error_code` | When |
|---|---|---|
| 400 | `INVALID_CURSOR`, `IDEMPOTENCY_KEY_REQUIRED`, `IDEMPOTENCY_KEY_INVALID` | The request is malformed |
| 401 | `UNAUTHENTICATED` (from the filters), `INVALID_CREDENTIALS`, `INVALID_REFRESH_TOKEN` | There is no valid identity. The response carries a `WWW-Authenticate: Bearer …` header. |
| 403 | `FORBIDDEN` | The token is valid but lacks the scope |
| 404 | `NOT_FOUND` | The resource is missing or not yours |
| 409 | `EMAIL_TAKEN`, `INSUFFICIENT_BALANCE`, `BOOKING_REF_CONFLICT`, `BOOKING_REF_RELEASED`, `RESERVATION_NOT_COMMITTABLE`, `RESERVATION_NOT_RELEASABLE`, `RESERVATION_EXPIRED`, `IDEMPOTENCY_KEY_IN_PROGRESS` | The request conflicts with the current state |
| 422 | `VALIDATION_FAILED` (with `fields`), `IDEMPOTENCY_KEY_REUSED` | The request is well formed but invalid |
| 429 | `RATE_LIMITED` | Too many requests for this rule and key. Wait `Retry-After` seconds. |
| 500 | `INTERNAL_ERROR` | A bug. It is logged, and the detail is generic. |
| 503 | `RATE_LIMITER_UNAVAILABLE` | Login or register while the limiter's Redis is down (fail closed) |
