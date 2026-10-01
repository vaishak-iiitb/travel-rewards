# STATE.md (after S6)

## Modules
- platform-commons   Spring-context/web/jdbc library (S2 + S3)              package com.travelrewards.commons
- events-contract    (empty jar; S8 fills it)                              package com.travelrewards.events
- rewards-service    Spring Boot :8081, DB rewards_db (S4 ledger, S5 wallet, S6 reservations)  package com.travelrewards.rewards
- booking-service    Spring Boot :8082, DB booking_db                      package com.travelrewards.booking
- payment-simulator  Spring Boot :8083, DB payment_db                      package com.travelrewards.payment
- spend-simulator    plain Java CLI placeholder                            package com.travelrewards.spend

## Stack
Java 21, Spring Boot 3.5.0 (parent POM = BOM), Maven multi-module, Spring JdbcClient (no JPA), Flyway, Postgres 16. Testcontainers only (never H2).

## rewards-service package layout
```
com.travelrewards.rewards
  RewardsApplication      scanBasePackages = {rewards, com.travelrewards.commons}
  config/JdbcClientConfig  @Bean JdbcClient jdbcClient(DataSource)
  ledger/                  (S4)
    AccountType, Direction, LedgerAccount, Entry, Journal, UnbalancedJournalException,
    LedgerAccountRepository
    LedgerService            post(Journal) -> UUID   [UNCHANGED signature/behavior]
                              tryPost(Journal) -> PostResult(journalId, newlyPosted)   [NEW, S6]
                              balanceOf, entryCountForJournal
  wallet/                  (S5 + S6)
    Wallet, CoinLot                                           [S5]
    WalletRepository          ensureWalletRow, lockForUpdate, find, incrementAvailable   [S5]
                              moveAvailableToReserved, moveReservedToAvailable,
                              decrementReserved, decrementAvailable                       [S6, new]
    CoinLotRepository         insert, existsBySourceJournalId, sumRemaining,
                              countForUser, expiringSoon                                 [S5]
                              lockUnexpiredFefo(userId, now), decrementRemaining,
                              incrementRemaining                                         [S6, new]
    WalletService             credit(...) -> UUID — unchanged since S5                   [S5]
    ReservationStatus          enum RESERVED, COMMITTED, RELEASED, EXPIRED               [S6]
    CoinReservation            record(id, userId, bookingRef, amount, status, expiresAt) [S6]
    CoinLotAllocation          record(reservationId, lotId, amount)                      [S6]
    ClawbackResult              record(userId, requested, clawedBack, shortfall)          [S6]
    CoinReservationRepository   tryInsert, find, findByBookingRef, transitionStatus      [S6]
    CoinLotAllocationRepository insert, forReservation                                   [S6]
    ReservationService           reserve(userId, amount, bookingRef, expiresAt) -> CoinReservation
                                  commit(reservationId)
                                  release(reservationId)
                                  clawback(userId, requestedCoins, sourceId) -> ClawbackResult
                                  find(reservationId) -> CoinReservation                  [S6]
```

## Test-only support code
- `testsupport/TestUsers.insert(JdbcClient) -> UUID` — unchanged since S5, still required for any wallet-touching test (FK to `users`).

## Public classes/interfaces (that later sessions may depend on)
- Everything from S2-S5 unchanged in behavior. `LedgerService.post()` signature/behavior is identical to S4 — `tryPost()` is purely additive.
- `ReservationService.reserve/commit/release/clawback` — **S19-22 (the saga's ReserveCoinsStep/CommitCoinsStep) call these four methods directly; this is the exact TCC participant the saga orchestrates.**
- `ReservationService.REDEEMED_ACCOUNT_CODE` = `"SYS:REDEEMED"`, `CLAWBACK_ACCOUNT_CODE` = `"SYS:CLAWBACK"` — reuse these constants, don't re-declare the strings.
- `ClawbackResult.hasShortfall()` — **S24 (observability) should turn a non-zero shortfall into a real metric**, currently only an SLF4J warn log.

## DB
No new migration this session — S6 is pure Java against tables `V002__rewards_schema.sql` (S4) already created (`coin_reservations`, `coin_lot_allocations` were already in that migration, unused until now).

FK note (unchanged since S5): `coin_wallets.user_id REFERENCES users(id)` is real; `TestUsers.insert` satisfies it in every test.

## Infra (docker-compose)
- postgres:16 host port 5433 (user/pass postgres/postgres), DBs: rewards_db, booking_db, payment_db
- redis 6379
- kafka (KRaft, apache/kafka:3.9.0) host localhost:9092, in-network kafka:19092
- kafka-ui http://localhost:8090

## Kafka topics
None yet (S8).

## Make targets
up, down, reset, logs, ps, build, test, verify, verify-env

## Test count and status
- 3 services x 2 smoke tests = 6 (green as of S1)
- platform-commons: 42 tests (green as of S3)
- rewards-service through S5: 27 tests (green as of S5: 6 Journal + 7 LedgerService + 4 LedgerAccountRepository + 2 smoke + 7 WalletService — note: S5 handoff said 8, actual was 7, corrected here)
- rewards-service S6 additions, green after one fix-up (see below):
  - ReservationServiceTest: 13 tests (handoff originally said 14 - miscounted again, corrected here), including the 200-thread headline concurrency test and a FEFO-split-across-lots test
  - S6 total: 13 new tests; rewards-service running total: 40; project-wide running total: 82

## Fix-up log
- **S6, `ReservationServiceTest.twoHundredParallelReservesOnBalanceForExactlyFiftySucceedExactlyFifty`**: originally used `DriverManagerDataSource`, which opens one new physical connection per request with no pooling/cap. 200 threads each starting a transaction via `TransactionTemplate` exceeded Postgres's default `max_connections=100` ("sorry, too many clients already"), a `CannotCreateTransactionException`. Fixed by switching this test file's `DataSource` to a bounded `HikariDataSource` (`maximumPoolSize=50`), the same pool Spring Boot uses by default in production, with explicit cleanup in an `@AfterAll`. **Only this one test file was changed** - `WalletServiceTest`'s 50-thread test stayed on `DriverManagerDataSource` because 50 concurrent connections is safely under the 100 default and it already passed. Rule of thumb for any future test pushing concurrency past roughly 80-90 simultaneous transactions against one Testcontainers Postgres: use a pooled `DataSource`, not `DriverManagerDataSource`.

## Known issues / TODOs
- `ReservationService.clawback` does not yet have a caller anywhere in the codebase (no refund API/event exists until much later sessions) — tested directly, which is correct for this session's scope, but flagging that it's currently dead code from the app's point of view until a refund flow calls it.
- The 200-thread concurrency test uses `Executors.newFixedThreadPool(200)` sized to exactly match its `CyclicBarrier`'s party count — **this match is required, not cosmetic** (a smaller pool hangs the test forever rather than failing it). Keep this in mind for any future barrier-based concurrency test added to this project.
- platform-commons is a dependency of rewards-service only; booking-service and payment-simulator still don't depend on it.
- Spring Boot patch version 3.5.0 pinned; bump later if desired.
