# Velocity rules on bookings (S27 stretch)

Everything here is simulated. There is no real fraud scoring, issuer signal or card network. The engineering point is the data structure: how to cap *distinct things* and *sums* over a rolling window, atomically, across instances, and without double-counting retries.

## What it does
For each user, over a rolling 24 h, and only for bookings with a cash part:

| Rule | Member | Weight | Limit | Over the limit |
|---|---|---|---|---|
| Distinct cards | SHA-256 of the card token | 1 | 3 | 429 `VELOCITY_TOO_MANY_CARDS` + `Retry-After` |
| Cash charged to cards | Idempotency-Key | cash paise | 50,000,000 (Rs 5,00,000) | 429 `VELOCITY_CASH_LIMIT` + `Retry-After`. If one booking alone is above the cap: 422 |

The check runs in `BookingController` as the **last** fail-fast check, after the quote and the coin pre-check, and before the idempotent transaction. A request that fails a cheap validation therefore never uses up the window, and a replay of an accepted request skips the check entirely.

Settings are under `booking.velocity.*`. The rules are on by default and off in the test yml. The load-test profile and the e2e stack raise the cash cap.

## How it works
`commons/ratelimit/SlidingWindowLimiter` runs `ratelimit/sliding_window.lua`. The script uses two keys, which share a `{hash tag}` so that a Redis Cluster keeps them in one slot:
- a ZSET, mapping each member to the time it was last seen;
- a HASH, mapping each member to its weight.

One script call does all of this:
1. Prune the entries at or older than `now - window`, from both keys.
2. Sum the weights that remain.
3. Decide:
   - **The member is already present:** allow it, add no weight, and move its time forward with `ZADD GT` (a slow clock never moves it back).
   - **Otherwise, if it fits:** add it.
   - **Otherwise:** walk the entries oldest first until enough weight would have left the window. That gives `retry_after`; if the member's weight alone exceeds the limit, it gives "never".

## Tests
- `SlidingWindowLimiterTest` (8 tests, real Redis) covers:
  - distinct counting, and a member seen again being free;
  - the window sliding from each member's latest use, exact to the millisecond;
  - the rolling sum, and `retry_after` from the oldest entries;
  - the never-fits case and argument checks;
  - a caller with a slow clock;
  - 40 threads behind a `CyclicBarrier` against a limit of 3: exactly 3 are allowed;
  - fail open and fail closed with Redis down.
  - **Break-it:** with the script's limit check replaced by "always add", 40 of 40 were allowed.
- `VelocityIntegrationTest` (5 tests, real HTTP, Postgres and Redis) covers:
  - a 4th card gives 429 with `Retry-After: 86400`, while a known card and another user's card both pass;
  - the cash cap, a replay not being limited, and the window sliding after 24 h;
  - one booking above the whole cap gives 422;
  - coins-only bookings are not checked;
  - with Redis stopped, the rules fail open.
  - **Break-it:** with the controller's call removed, 3 of the 5 tests failed (202 where 429 or 422 was expected).

## Design choices and trade-offs
| Choice | Rejected | When the alternative wins |
|---|---|---|
| A weighted sliding-window log (ZSET + HASH) | The token bucket from S25 | It counts requests, not distinct members or money, and charges a retry again. It wins for request-rate limiting, which stays on it |
| One exact log entry per member | A sliding-window counter (two fixed buckets interpolated) | The counter uses constant memory. It wins when members are many (requests); here there are a handful per user per day |
| The Idempotency-Key as the cash member | The booking id | The booking doesn't exist yet when the check runs (it runs before the transaction). The key is the client's intent, so a concurrent duplicate is also counted once |
| Counting attempts that pass, even if the saga later fails | Counting only confirmed bookings | For card testing, the attempts *are* the signal. A legitimate user whose payment was declined uses up a slot; the cap is sized so that is rarely felt. Counting confirmations wins for loyalty-style caps |
| Fail open | Fail closed (the blueprint's stance for fraud) | These rules sit in front of a gateway authorization that still has to pass, and the invariants live in Postgres. A real issuer-side spend check that *declines* transactions should fail closed |
| Recording the card before checking cash | A two-phase "check both, then record both" | A blocked-by-cash attempt has still used its card, which is acceptable for card testing. Two phases would need a second script or a combined one |
| Hashing the card token | Storing the token | The token never reaches Redis, the same no-PII-in-logs stance as ADR-24 |
| 429 for "wait", 422 for "never" | 429 for both | A client honouring `Retry-After` would wait for something that can never succeed |

## Interview angle
- *Token bucket vs sliding-window log vs sliding-window counter.* A bucket allows bursts and costs O(1). A log is exact and costs O(n) memory. A counter is approximate and costs O(1). Choose by what you count and how many.
- *Why is this not a correctness control?* Overselling and overspending are prevented by row locks and constraints. Velocity limits only shape risk, which is why they may fail open.
- *Atomicity.* Prune, sum, check and add in Java would race. The concurrency test shows 40 of 40 allowed when the check is removed.
