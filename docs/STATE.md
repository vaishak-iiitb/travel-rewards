# STATE.md (after S4)

## Modules
- platform-commons   Spring-context/web/jdbc library (S2 + S3)          package com.travelrewards.commons
- events-contract    (empty jar; S8 fills it)                          package com.travelrewards.events
- rewards-service    Spring Boot :8081, DB rewards_db (S4: ledger)      package com.travelrewards.rewards
- booking-service    Spring Boot :8082, DB booking_db                  package com.travelrewards.booking
- payment-simulator  Spring Boot :8083, DB payment_db                  package com.travelrewards.payment
- spend-simulator    plain Java CLI placeholder                        package com.travelrewards.spend

## Stack
Java 21, Spring Boot 3.5.0 (parent POM = BOM), Maven multi-module, Spring JdbcClient (no JPA), Flyway, Postgres 16. Testcontainers only (never H2).

## rewards-service package layout
```
com.travelrewards.rewards
  RewardsApplication      scanBasePackages = {rewards, com.travelrewards.commons} — picks up GlobalExceptionHandler, CorrelationIdFilter
  config/
    JdbcClientConfig      @Bean JdbcClient jdbcClient(DataSource) — wraps Boot's autoconfigured DataSource
  ledger/
    AccountType            enum LIABILITY, EXPENSE, REVENUE, CONTRA
    Direction               enum DEBIT, CREDIT
    LedgerAccount           record(id, code, type, userId); static userCoinsCode(userId)
    Entry                   record(accountId, direction, amount>0); static debit()/credit()
    Journal                 record(sourceType, sourceId, entries); assertBalanced() throws UnbalancedJournalException
    UnbalancedJournalException  extends commons ValidationException, errorCode "LEDGER_UNBALANCED_JOURNAL"
    LedgerAccountRepository  getOrCreate(code, type, userId); userCoinsAccount(userId); systemAccount(code, type)
    LedgerService            post(Journal) -> UUID (idempotent on source_type+source_id); balanceOf(accountId) -> long (raw credit-debit net); entryCountForJournal(journalId)
```

## platform-commons package layout (unchanged since S3)
```
com.travelrewards.commons
  money/ id/ time/ error/ web/ outbox/ idempotency/   (see S2/S3 notes for details)
```

## Public classes/interfaces (that later sessions may depend on)
- Everything from S2/S3 (Money, Ids, TimeConfig, error model, CorrelationIdFilter, OutboxRepository, ProcessedMessageRepository, IdempotencyService) — unchanged.
- `LedgerAccountRepository(JdbcClient, Clock).userCoinsAccount(UUID userId) -> LedgerAccount` and `.systemAccount(String code, AccountType type) -> LedgerAccount` — get-or-create, safe to call repeatedly.
- `LedgerService(JdbcClient, Clock).post(Journal) -> UUID journalId` — throws `UnbalancedJournalException` before touching the DB if debits != credits; idempotent on `(sourceType, sourceId)`.
- `LedgerService.balanceOf(UUID accountId) -> long` — raw `sum(credit) - sum(debit)`; sign interpretation is per `AccountType` (see ledger notes), not baked into this method.
- **S5 (wallet/lots) will call `LedgerService.post` for every EARN/EXPIRE/CLAWBACK and `LedgerAccountRepository.userCoinsAccount` to get the account to credit** — this is the seam the next session builds on.

## DB
Flyway migrations per service:
- rewards-service: `V001__reliability_primitives.sql` (outbox, processed_messages, idempotency_keys) + **`V002__rewards_schema.sql`** (this session) — the full rewards schema from blueprint 5.5: users, cards, card_transactions, card_transaction_events, reward_rules, coin_wallets, coin_lots, coin_reservations, coin_lot_allocations, **ledger_accounts, ledger_journals, ledger_entries** (+ append-only triggers), earn_decisions, reward_cap_usage.
  - Only the `ledger_*` tables are used by Java code as of S4. `coin_wallets`/`coin_lots`/`coin_reservations`/`coin_lot_allocations` (S5-S6) and `reward_rules`/`earn_decisions`/`reward_cap_usage` (S7) already exist in the schema; those sessions are pure Java against tables created here.
  - **users/cards/card_transactions have FK-dependent columns** (`card_transactions.user_id -> users.id` etc.) that no test currently exercises — S9's transaction state machine is the first session that will insert real rows there. If S4/S5/S6/S7 tests need a `user_id` for a ledger/wallet account, they use a bare `UUID.randomUUID()` with **no corresponding `users` row**, which works today only because `ledger_accounts.user_id` and `coin_wallets.user_id` are *not* declared with a `REFERENCES users(id)` FK constraint in the blueprint DDL (checked: `ledger_accounts.user_id UUID` has no FK; `coin_wallets.user_id UUID PRIMARY KEY REFERENCES users(id)` **does** have one — so S5's wallet tests will need to either insert a `users` row first or the constraint will reject it. Flag this explicitly for S5.
- booking-service, payment-simulator: `V001__reliability_primitives.sql` only so far.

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
- platform-commons: 42 tests green as of S3
- rewards-service S4 additions (not yet run — verify locally):
  - JournalTest: 6 tests (pure unit, no DB)
  - LedgerAccountRepositoryTest: 4 tests (Testcontainers)
  - LedgerServiceTest: 8 tests (Testcontainers), including a 200-journal randomized global-balance invariant test (seed 42) and two append-only-trigger tests
  - S4 total: 18 new tests

## Known issues / TODOs
- **FK risk flagged above**: `coin_wallets.user_id` has `REFERENCES users(id)`, but S4's tests never insert a `users` row (ledger_accounts.user_id has no FK, so S4 was unaffected). S5 must either insert a `users` row per test user before creating a wallet, or this will fail with a foreign-key-violation at runtime. Written here so S5 doesn't get surprised.
- platform-commons is now a dependency of rewards-service only; booking-service and payment-simulator still don't depend on it. Add when each needs Money/error model/outbox/idempotency (booking-service likely S15-18, payment-simulator likely S14).
- booking-service and payment-simulator still lack a `JdbcClientConfig` — add when each starts writing repositories against its own schema.
- Spring Boot patch version 3.5.0 pinned; bump later if desired.
