# ADR-20 API idempotency

**Decision:** Every mutating internal POST takes an `Idempotency-Key` header. The server stores (scope, key, request hash, status, response) in `idempotency_keys`, using the Stripe-style rules in blueprint §4. Replaying the same key with the same request returns the stored response. The same key with a different request gets 422. A key still in flight gets 409.

**Implementation notes (S13):**
- `IdempotentExecutor` (platform-commons) runs the key insert, the business effect and the stored response in **one** Postgres transaction:
  - If the effect fails, the key is never recorded, so it can't get stuck IN_PROGRESS.
  - A concurrent duplicate blocks on the key's primary-key index until the first transaction commits, then replays the stored answer.
  - The cost: the action may touch only this service's own database. Calls to other services cannot run inside it.
- Only successful responses are stored. A business error (409 insufficient balance) is re-evaluated on retry. This differs from Stripe, which also stores errors; see `docs/notes/rest-api-design.md`.
- The scope is the caller's principal (`svc:<token sub>`), so keys from different services never collide.
- Reservations also have a natural key (`booking_ref UNIQUE`). The two layers cover different failures: the Idempotency-Key replays the exact response, and the natural key guarantees one reservation per booking even if a client changes keys.
- Retention (added after S35): every service purges COMPLETED key rows older than `idempotency.retention` (default **7 days**, at least 24 h) nightly at 03:45 UTC (`idempotency.cleanup-cron`), 1,000 rows per DELETE, using a partial index on `created_at`. This is longer than the blueprint's 24-72 h on purpose: it outlives any client retry, and the saga never relies on a key that old, because a pre-pivot saga ends within the hold's 15-minute hard cap and post-pivot capture and commit are idempotent by state (capturing a CAPTURED payment or committing a COMMITTED reservation is a no-op). After the purge a retry with that key runs as a new request. The business data must refuse a repeat: booking's `UNIQUE (user_id, idempotency_key)` turns a late retry into 409 `IDEMPOTENCY_KEY_EXPIRED`, not a second booking. The purge counts `idempotency.keys.purged`.

**Chosen over:** natural keys only, which don't replay the response, and Redis with a TTL, which is not atomic with the DB write and can evict a key mid-retry.

**When the alternative wins:** for a single-row create with a client-generated id, a natural key alone (`INSERT ... ON CONFLICT`) is simpler and enough.
