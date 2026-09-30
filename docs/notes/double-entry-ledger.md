# Double-entry ledger (S4)

## Why double-entry, not a balance column
A single mutable `balance` column is fast to read but has no memory: you
can't answer "why did this change" or "was every change legitimate," and
concurrent updates need careful locking to avoid a lost update. Pure event
sourcing (balance = fold of all events) keeps full history but pays a real
read cost and needs snapshotting once history gets long enough - more
machinery than this project needs.

Double-entry, append-only, gives the audit trail of event sourcing at a
much lower read cost (a cached `coin_wallets.available`, built in S5,
answers "what's my balance" in O(1); the ledger is queried for history and
for detecting bugs, not for the hot path), and its core self-check - every
journal's debits equal its credits - catches an entire class of posting bugs
for free: if a bug ever posts money into existence or out of existence, the
sum stops balancing and it's immediately visible, rather than silently
corrupting a balance column.

## What "append-only" actually buys you
`forbid_mutation()` is a trigger, not just an application-level rule, on
purpose: even a bug in future code (or a DBA fat-fingering a manual `UPDATE`)
cannot alter or delete a posted ledger row. If a mistake happens, the fix is
always a new correcting journal (e.g. `CLAWBACK`), never an edit - which is
exactly how real accounting systems work, and exactly what makes the ledger
trustworthy as a source of truth rather than "probably correct."

`updatingALedgerEntryIsRejectedByTheAppendOnlyTrigger` and its DELETE
counterpart prove the trigger actually fires, not just that the SQL file
mentions one - this is the kind of test the project's "break-it check"
quality gate (build plan section 8) demands: if you commented out the
trigger, these two tests would immediately fail.

## Idempotent posting, the same shape as everywhere else in this codebase
`LedgerService.post` uses `INSERT ... ON CONFLICT (source_type, source_id) DO
NOTHING RETURNING id`, and falls back to a `SELECT` for the existing id on
conflict - the identical pattern `IdempotencyService.begin` and
`LedgerAccountRepository.getOrCreate` already use. Repeating this shape
deliberately, rather than inventing a new idiom per class, is itself a
design decision worth naming in an interview: "give me the row for this
natural key, creating it on first use" is one recurring need across outbox
dedupe, API idempotency, ledger accounts, and now ledger journals - one
demonstrable pattern for `ON CONFLICT DO NOTHING` + fallback SELECT.

This is what makes `LedgerService.post` safe to call twice for the same
`(sourceType, sourceId)`: a redelivered Kafka message in S10, or a retried
saga step in S19-22, posts the *same* journal source id and gets back the
existing journal's id with zero additional entries written -
`postingTheSameSourceTwiceIsIdempotentAndDoesNotDoublePost` proves entry
count stays at 2, not 4, after two calls.

## Sign convention: raw net, not a per-type "natural balance"
`balanceOf` always returns `sum(credits) - sum(debits)` for an account,
regardless of `AccountType`. A real accounting textbook would say
liability accounts are "credit-normal" (this convention matches that) while
expense accounts are "debit-normal" (so their `balanceOf` reads negative
under this convention, as `postingAnEarnJournalCreditsTheUserAccount` shows:
crediting the user account leaves `SYS:REWARDS_EXPENSE` at -500). Rather than
special-casing the sign per `AccountType` inside `LedgerService` - which
would hide the underlying mechanism behind per-type branching - the raw
number is always returned and every caller/UI decides how to display it.
Simpler code, and it keeps the one formula honest and testable in one place.

## Design choices and trade-offs
| Decision | Chosen | Rejected | Why the alternative would win |
|---|---|---|---|
| Bookkeeping | Double-entry, append-only | Mutable balance column, event sourcing | Balance column wins for a throwaway prototype with no audit requirement; event sourcing wins if you need to replay/rebuild arbitrary read models, not just a balance |
| Append-only enforcement | DB trigger | Application-level convention only | App-only enforcement wins if you fully trust every write path forever and want zero extra DB objects - a fragile bet for a ledger |
| Idempotent posting | `ON CONFLICT DO NOTHING` + fallback SELECT | A separate "already posted?" pre-check SELECT before INSERT | A pre-check has a race: two concurrent posts could both pass the check and both insert, unless you also rely on the unique constraint - so you need the constraint either way; skip the redundant pre-check |
| Property test | Seeded `java.util.Random`, 200 journals | jqwik (ADR-25 lists it as optional) | jqwik wins if you want shrinking (auto-minimizing a failing case) and a larger space of generated structures; a fixed seed already gives full reproducibility here without a new dependency |
