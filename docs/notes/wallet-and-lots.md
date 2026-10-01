# Wallet and coin lots (S5)

## FEFO vs FIFO
Coins are earned into batches ("lots"), each with its own `expires_at`
(default 12 months out - the caller supplies the actual expiry; S7's rule
engine will be the real caller in production). Redemption (S6) must consume
whichever coins are closest to expiring first - First-Expiring-First-Out -
not simply the oldest lot first (FIFO). The two coincide only if every lot
shares the same TTL; the moment rules have different expiry windows (a
promotional 3-month bonus alongside a normal 12-month earn), FIFO would let
the promotional coins quietly expire unused while FEFO spends them first,
which is both the fairer behaviour and the one a user actually expects.
`CoinLotRepository.expiringSoon` already returns lots `ORDER BY expires_at,
id` - the `id` tiebreak (UUIDv7, so time-ordered) makes ties between
same-expiry lots deterministic rather than arbitrary.

## Why a cached wallet balance at all, if the ledger already has the truth
The ledger (S4) is the source of truth and is auditable, but computing "what
can this user spend right now" by summing `ledger_entries` on every read
would mean scanning a user's entire posting history for every balance check
- fine at small scale, a real cost once a user has years of transactions.
`coin_wallets.available` is a cache, written in the *same transaction* as
the ledger post and the lot insert, so it can never drift from being
derivable from the ledger/lots - `walletAvailableEqualsSumOfLotsAfterSeveralCredits`
checks this invariant directly. S11's nightly reconciliation job will check
it independently, in production, as a second line of defense against any
future bug that breaks this invariant despite the same-transaction
guarantee.

## Row lock, not optimistic concurrency, for the wallet
`WalletRepository.lockForUpdate` takes a Postgres row lock
(`SELECT ... FOR UPDATE`) on the user's wallet row before any write. Chosen
over optimistic locking (`version` + retry-on-conflict) because contention
here is fundamentally per-user - two different users' wallets never
contend - so a lock held for the duration of one short transaction costs
nothing in practice, while optimistic locking would mean write amplification
from retries exactly when it matters most (many concurrent credits to the
same user, e.g. a burst of card-clearing events). Lock order is fixed
project-wide: ledger account lookups (which only ever insert-or-read, never
lock an existing row) happen first, the wallet row lock second, the lot
insert third - keeping that order consistent everywhere a wallet is touched
(S6's reserve/commit/release will follow it too) is what rules out deadlocks
between two operations on the same user.
`concurrentCreditsToTheSameUserStayConsistent` proves the lock actually
prevents a lost update: 50 threads credit the same wallet simultaneously and
the final total is exactly `50 * amountEach` - comment out `FOR UPDATE` and
this test should fail (the build plan's "break-it check", section 8).

## Idempotency: piggybacking on the ledger's own idempotency
`WalletService.credit` doesn't need its own separate idempotency table. It
calls `LedgerService.post`, which already returns the *same* journal id on a
duplicate `(sourceType, sourceId)` call (S4). `CoinLotRepository.existsBySourceJournalId`
then answers "did I already turn this journal into a lot + wallet
increment?" - if yes, the call is a no-op beyond that point. One idempotency
mechanism (the ledger's unique constraint), reused rather than duplicated.

## Transactions without `@Transactional`
`WalletService` is a plain object (`new WalletService(...)`, no Spring
`ApplicationContext` anywhere in its tests) wrapping its multi-step write in
a `TransactionTemplate` over `DataSourceTransactionManager`, not the
`@Transactional` annotation. `@Transactional` only takes effect through a
Spring AOP proxy, which a directly-constructed object never gets - using the
annotation here would silently do nothing, a subtle trap. `TransactionTemplate`
gives the identical atomicity guarantee as a plain method call, no proxy
needed, and keeps every test in this project fast (a Testcontainers Postgres
+ plain Java objects, no full `@SpringBootTest` context) while still using
real, idiomatic Spring transaction machinery under the hood.

## Design choices and trade-offs
| Decision | Chosen | Rejected | Why the alternative would win |
|---|---|---|---|
| Consumption order | FEFO (`ORDER BY expires_at, id`) | FIFO (`ORDER BY earned_at`) | FIFO wins only if every lot genuinely shares one TTL - then they're equivalent and FIFO is marginally simpler |
| Balance storage | Cached `coin_wallets.available`, written with the ledger post | Compute balance from `ledger_entries` on every read | Computing on read wins for a low-volume prototype with no performance requirement; wrong call once users accumulate years of history |
| Wallet concurrency | `SELECT ... FOR UPDATE` | Optimistic `version` + retry | Optimistic wins under very low contention with many independent writers per row - not this project's access pattern (contention is bursty, per-user) |
| Transactions | Programmatic `TransactionTemplate` | `@Transactional` on a Spring-managed bean | `@Transactional` wins once these classes are wired as real `@Service` beans inside a full `ApplicationContext` (likely from S12/S13 onward when REST controllers exist) - both are valid, this is a "not yet needed" call, not a rejection of the annotation |
| Instant JDBC binding | Convert to `java.sql.Timestamp` before binding | Bind `java.time.Instant` directly | Direct `Instant` binding wins once the exact pgjdbc version's `setObject(Instant)` support is confirmed - untested here, so the unambiguous path was chosen |
