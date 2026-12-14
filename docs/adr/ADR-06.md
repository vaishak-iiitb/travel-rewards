# ADR-06 Coin bookkeeping: append-only double-entry ledger + cached wallet

**Decision:** Every coin movement is a journal in `ledger_journals` with at least two `ledger_entries` (DEBIT and CREDIT, amounts > 0). Each journal is balanced (sum of debits = sum of credits), and journals are idempotent by `(source_type, source_id)`.

Accounts:
- user liability accounts `USER:<id>:COINS`;
- system accounts `SYS:REWARDS_EXPENSE`, `SYS:REDEEMED`, `SYS:EXPIRED` and `SYS:CLAWBACK`.

| Event | Debit | Credit |
|---|---|---|
| Earn on clearing | `SYS:REWARDS_EXPENSE` | `USER:x:COINS` |
| Redeem (reservation committed) | `USER:x:COINS` | `SYS:REDEEMED` |
| Expiry | `USER:x:COINS` | `SYS:EXPIRED` |
| Clawback on refund | `USER:x:COINS` | `SYS:CLAWBACK` |

`coin_wallets` caches `available` and `reserved`, updated **in the same transaction** as the posting. Entries are never updated or deleted; a correction is a new journal.

A nightly `ReconciliationService` checks every user:
- wallet total equals the ledger balance;
- `available` equals the sum of lot `remaining`;
- `reserved` equals the sum of RESERVED reservations.

It reports through the `rewards.reconciliation.mismatches` gauge and never repairs anything (docs/runbook.md).

**Chosen over:**
- A single mutable balance: no history, no audit, and lost updates.
- Single-entry signed rows: no balance invariant to catch a one-sided posting.
- Pure event sourcing: replay cost, snapshots and complexity beyond what is needed here.

**When the alternative wins:** a balance with no audit requirement (game scores, counters). Full event sourcing when the history itself is the product and temporal queries are common.

See docs/notes/double-entry-ledger.md.
