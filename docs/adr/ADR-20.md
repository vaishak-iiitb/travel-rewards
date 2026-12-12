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
- Key rows are never cleaned up yet (blueprint: 24-72 h TTL). That is listed under known issues and is due in S24/S25.

**Chosen over:** natural keys only, which don't replay the response, and Redis with a TTL, which is not atomic with the DB write and can evict a key mid-retry.

**When the alternative wins:** for a single-row create with a client-generated id, a natural key alone (`INSERT ... ON CONFLICT`) is simpler and enough.
