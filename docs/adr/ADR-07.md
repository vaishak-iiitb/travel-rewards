# ADR-07 Expiry: coin lots consumed first-expiring-first-out

**Decision:** Each earn creates a `coin_lots` row with `remaining` and `expires_at` (12 months; `rewards.coin-expiry-months`). A coin reservation (the first half of a redemption, ADR-15) locks the wallet and walks the unexpired lots `ORDER BY expires_at, id` (`FOR UPDATE`), decrementing `remaining`. It records `coin_lot_allocations`, so a release (a compensated booking) restores exactly the lots it took. The expiry job (every minute) posts an EXPIRE journal for each lot past `expires_at` and zeroes it. Clawback takes min(requested, available) and reports any shortfall.

**Chosen over:**
- One balance plus a periodic "expire coins older than N": cannot tell which coins expired after partial redemptions.
- FIFO by earn time: only correct while every lot has the same TTL.

**When the alternative wins:** points that never expire (no lots needed), or a program where only the total matters and expiry is a whole-balance event, such as an inactivity rule.

See docs/notes/wallet-and-lots.md.
