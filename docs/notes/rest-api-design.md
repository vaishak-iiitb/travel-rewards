# S13: REST API design (rewards-service)

Reference: `docs/api/rewards.md`. OpenAPI: `/v3/api-docs`. Demo: `scripts/demo-rewards.sh`.

## What was built
- **User reads** (`/api/wallet`, `/api/wallet/lots`, `/api/ledger/statement`, `/api/transactions`). Each is keyed by the token's `sub`, and none takes a user id.
  - They run on `RewardsReadRepository`, a read-only query class.
  - The write-side repositories create rows on first touch (wallet row, ledger account). A GET must never do that, so reads don't use them.
- **Internal TCC endpoints** for the saga: `POST /internal/reservations`, `/{id}/commit`, `/{id}/release`, and `GET /{id}`.
  - They require service tokens and an `Idempotency-Key`.
  - They run through `IdempotentExecutor` (ADR-20).
- **Errors.** 401 and 403 from the security filters now use the same problem+json shape as every other error (`ProblemAuthHandlers`), while keeping `WWW-Authenticate`. Constraint violations on `@RequestParam` give 422 with `fields`, the same shape as body validation.
- **Fix, separate commit (`eedfc13`).** Committing a RESERVED reservation past its `expires_at` now gives 409 `RESERVATION_EXPIRED`. Before, the outcome depended on whether the sweeper had run yet.
- **V005.** Keyset indexes `(account_id, id)` and `(user_id, authorized_at DESC, id DESC)`, plus `earn_decisions(card_transaction_id)`.
- **Simulator.** `--user-ids=<uuid>,...` spends for known users. Each user gets one card, whose id is derived from the user id.

## Status codes
| Situation | Code | Why |
|---|---|---|
| Created a reservation | 201 | A new resource. Replays return 201 as well, because the stored status is replayed. |
| Commit/release on a reservation already in that state | 200 | Idempotent by state: the caller wanted that state, and it has it. |
| No or invalid token | 401 + `WWW-Authenticate: Bearer` | Authentication is missing (RFC 6750). |
| Valid token, wrong scope | 403 | Authenticated but not allowed. |
| Another user's id, unknown reservation | 404 | Never 403 for an id the caller doesn't own: that would confirm the id exists. |
| Insufficient balance, wrong state, booking_ref reused, key in flight | 409 | The request is fine; the current state conflicts. A retry may succeed later. |
| Bad field, key reused with another payload | 422 | Well-formed but semantically invalid. Retrying unchanged will never succeed. |
| Unreadable cursor, missing Idempotency-Key | 400 | The request itself is malformed. |

## Safe vs idempotent methods
- GETs are *safe*: they change nothing, and they do not even create a wallet row (hence the separate read repository).
- The internal POSTs are made *idempotent* in three layers:
  1. An `Idempotency-Key` replays the exact response.
  2. `booking_ref UNIQUE` allows one reservation per booking whatever key is sent.
  3. Commit and release are idempotent by state transition (`WHERE status = 'RESERVED'`).
- These three cover different failures:
  - a lost response after success (layer 1);
  - a client that changed keys (layer 2);
  - a commit after a timeout whose first attempt actually landed (layer 3).

## Pagination: cursor (keyset) over offset
- The statement uses `WHERE account_id = ? AND id < :cursor ORDER BY id DESC LIMIT n+1`. The extra row tells us whether there is a next page without running a COUNT.
- Transactions use `(authorized_at, id) < (:at, :id)`. The id makes the order total, so rows with equal timestamps never cross a page boundary twice or not at all. Break-it: dropping the id made `transactionPagesCoverEveryTransactionOnceEvenWithEqualTimestamps` fail.
- Offset pagination (`OFFSET 40`) shifts when new rows arrive: a page repeats rows or skips them, and the database still reads and discards the first 40 rows. The test `statementPagesAreStableWhileNewEntriesArrive` inserts entries between page reads and checks there are no repeats and no gaps.
- **Costs of keyset pagination.**
  - There is no "jump to page 7" and no total count. That is fine for a feed or a statement.
  - The cursor is tied to one sort order.
  - Cursors are opaque base64url text with a version prefix (`v1|e|981`), so the format can change later. A cursor from another list gets 400 `INVALID_CURSOR`.

## N+1 avoided
`/api/transactions` returns `coins_earned` per row through a correlated `SUM` in the same query, served by the new `earn_decisions(card_transaction_id)` index. The naive alternative is one earn query per transaction, which costs 21 round trips for a 20-row page.

## Versioning
- The URLs are unversioned (`/api/...`), and the document is "v1" in OpenAPI. Changes are additive only: new optional fields, and clients ignore unknown fields.
- A breaking change would get `/api/v2/...` routes beside v1, not a media-type version. URL versions are easier to route, log and test, and this API has one client per side.
- Events are versioned separately, through `event_version` in the envelope.

## Error model
- RFC 7807 problem+json everywhere. `error_code` is the stable contract; `detail` is human text and may change.
- Codes are listed in `docs/api/rewards.md`.
- 401 detail text is deliberately generic, for example "Missing, invalid or expired access token". Why a token failed (signature, audience, expiry) helps an attacker more than a client.

## Demo (2026-12-12, local Compose, `scripts/demo-rewards.sh`)
Abridged real output:
```
== Publish 20 simulated card transactions for this user (20% duplicate deliveries, no refunds)
Published 41 events for 20 transactions:  cleared: 21, authorized: 20      <- one CLEARED delivered twice
== Wait for the consumer to credit coins
{"available": 263, "reserved": 0, "total": 263, "expiring_soon_coins": 0, ...}
== Transactions, first page of 3, then the next page via next_cursor
  ... 3 items ..., "next_cursor": "djF8dHwyMDI2LTEy..."      then the next 3 external ids
== booking-service stand-in reserves 10 coins (Idempotency-Key), then retries the same call
-- first   HTTP/1.1 201   Idempotent-Replayed: false   {"reservation_id":"01a26b8e-e16f-…","status":"RESERVED",…}
-- retry   HTTP/1.1 201   Idempotent-Replayed: true    same reservation_id, same expires_at
{"available": 253, "reserved": 10}
== Commit the reservation (coins are spent)
{"available": 253, "reserved": 0}
{"type":"REDEEM","coins_delta":-10,"reference":"demo-booking-…"}
== Errors are problem+json with an error_code
{"status":401,"error_code":"UNAUTHENTICATED"}
{"status":409,"error_code":"INSUFFICIENT_BALANCE"}
{"status":400,"error_code":"IDEMPOTENCY_KEY_REQUIRED"}
```
The coin amounts depend on the seed rules and on the simulator seed (`--seed=7`). The external ids are random on every run.

## Tests
- `RewardsApiIntegrationTest` (12, real HTTP + Postgres + Redis) covers:
  - the four reads agreeing with each other (wallet = sum of earn = sum of statement deltas = sum of lots);
  - user isolation and expiring-soon;
  - both pagination tests;
  - the full 400/401/403/404/409/422 matrix;
  - replay of a retried reserve;
  - 6 concurrent same-key reserves (one reservation, all get it);
  - booking_ref as a natural key;
  - the commit/release TCC rules and the expired commit;
  - the OpenAPI document.
- `IdempotentExecutorTest` (7, platform-commons): replay, payload mismatch, per-caller scope, a failed action leaving no key, 8 concurrent same-key callers, malformed keys, and an empty body.
- Break-it checks, each done and then restored:
  - With `begin()` committed in its own transaction, `aFailedActionLeavesNoKeyBehindSoARetryRunsIt` and both concurrent tests fail (409 IN_PROGRESS).
  - Without the id tiebreak, the equal-timestamp pagination test fails.

## Design choices and trade-offs
- **One transaction for key + effect + response vs Stripe's separate phases.** One transaction gives a simple and strong guarantee: no stuck keys, and a concurrent duplicate waits and then replays instead of getting 409. The cost: the action must be local to this database. Booking's saga calls other services, so it needs the stored-phase variant (a key row kept IN_PROGRESS across remote calls, with recovery). That comes in S17.
- **Business errors are not stored.** A retry after 409 INSUFFICIENT_BALANCE is evaluated again; Stripe would replay the 409. We prefer this because the saga retries only on timeouts, and a balance that changed in between should count. Strict replay semantics would mean storing error responses in a second transaction, after the business transaction rolled back.
- **Replay returns the stored JSON as `jsonb`.** It is the same value as the original, but the key order may differ. Clients parse JSON, so this is acceptable. Byte-exact replay would need a `text` column.
- **201 on a natural-key hit** (a new Idempotency-Key, an existing booking_ref): this returns the existing reservation as 201, not 200. `ReservationService.reserve` doesn't report whether it created the row. Changing that is a domain-signature change for a status-code nicety; deferred.
- **`next_cursor` is always present** (null at the end), even though the API omits nulls elsewhere. "No more pages" should never look like a missing field.
- **Expiring soon = 30 days, fixed.** This is a product rule, not a setting, until someone needs it configurable.
- **`/api/wallet/lots` is limited, not paginated.** A user has few lots (one per earning transaction per year), so `limit` (max 500) is enough. A cursor would be needed past that.
- **springdoc-openapi (new dependency, pinned 2.8.9)** generates the document from the controllers, so the spec cannot drift from the code. The hand-written `docs/api/rewards.md` can drift, and the integration test only checks that the main paths appear in the generated document.
