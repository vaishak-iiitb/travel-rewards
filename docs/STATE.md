# STATE.md (after S7)

## Modules
- platform-commons   Spring-context/web/jdbc library (S2 + S3)                     package com.travelrewards.commons
- events-contract    (empty jar; S8 fills it)                                     package com.travelrewards.events
- rewards-service    Spring Boot :8081, DB rewards_db (S4 ledger, S5 wallet, S6 reservations, S7 rule engine)  package com.travelrewards.rewards
- booking-service    Spring Boot :8082, DB booking_db                             package com.travelrewards.booking
- payment-simulator  Spring Boot :8083, DB payment_db                             package com.travelrewards.payment
- spend-simulator    plain Java CLI placeholder                                   package com.travelrewards.spend

## Stack
Java 21, Spring Boot 3.5.0 (parent POM = BOM), Maven multi-module, Spring JdbcClient (no JPA), Flyway, Postgres 16. Testcontainers only (never H2).

## rewards-service package layout
```
com.travelrewards.rewards
  RewardsApplication, config/JdbcClientConfig          (unchanged since S4)
  ledger/     (S4 + S6's tryPost addition - see prior STATE.md history)
  wallet/     (S5 + S6 - see prior STATE.md history)
  rules/      (S7, new this session)
    Operator              enum IN, EQ, GTE, LTE, BETWEEN
    Stacking               enum EXCLUSIVE, ADDITIVE
    TxnContext              record(category, amountPaise, mcc); fieldValue(String) for Condition lookup
    ConditionEvaluator       Strategy interface
    ConditionEvaluators      package-private registry, one evaluator per Operator
    Condition                record(field, op, value:JsonNode); test(TxnContext) - package-private
    RewardAction              sealed interface; RateBps(value), FlatCoins(value); Jackson @JsonTypeInfo "type" discriminator
    Cap                       record(period, maxCoins) - only "MONTH" period implemented
    RewardRule                 record(ruleId, version, priority, stacking, conditions, action, cap, effectiveFrom, effectiveTo); matches(ctx, now)
    RuleContribution, EarnDecision   explainability records
    RuleJsonMapper             package-private; snake_case ObjectMapper for conditions/action/cap JSONB
    RewardRuleRepository        findActive() -> List<RewardRule>, parses JSONB columns
    RuleCache                   loads once at construction; refresh() reloads, atomic swap via AtomicReference
    RewardCapUsageRepository     tryConsume(userId, ruleId, periodKey, requested, maxCoins) -> long granted (atomic, partial-grant-safe); usedSoFar(...)
    RuleEngine                   evaluate(TxnContext, userId) -> EarnDecision; stacking resolution policy documented in rule-engine.md
```

## Public classes/interfaces (that later sessions may depend on)
- Everything from S2-S6 unchanged.
- `RuleEngine.evaluate(TxnContext ctx, UUID userId) -> EarnDecision` — **S9's EarnService (the transaction-state-machine's CLEARED handler) is the first real caller.** Construct with `new RuleEngine(ruleCache::rules, rewardCapUsageRepository, clock)`.
- `EarnDecision.totalCoins()` is what S9 will pass to `WalletService.credit(userId, totalCoins, expiresAt, "EARN", cardTransactionId)` — **S9 must decide `expiresAt` itself (e.g. `clock.instant().plus(12, MONTHS)`)**; `RuleEngine` does not set lot expiry, only coin amounts.
- `RuleCache(RewardRuleRepository)` — constructed once per service lifetime (e.g. a `@Bean` in a future config class); call `.refresh()` after any future rule-admin write (no such write path exists yet).
- `RewardCapUsageRepository.tryConsume` — reusable any time a different kind of capped counter is needed, not just reward rules, though no other caller exists yet.

## DB
Flyway migrations per service:
- rewards-service: `V001__reliability_primitives.sql`, `V002__rewards_schema.sql`, **`V003__reward_rules_seed.sql`** (this session — 3 example rules: an EXCLUSIVE travel-5x with a monthly cap, an uncapped ADDITIVE base-1x, and a capped ADDITIVE FLAT_COINS dining bonus with an effective-to date).
- booking-service, payment-simulator: `V001__reliability_primitives.sql` only so far.

FK note (unchanged since S5): `coin_wallets.user_id REFERENCES users(id)` is real; `reward_cap_usage.user_id` has **no FK** (checked against V002 schema), so S7's cap tests use bare random UUIDs with no `TestUsers.insert` needed — only wallet-touching tests need that helper.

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
- rewards-service through S6: 40 tests (green as of S6, Hikari fix-up applied: 6 Journal + 7 LedgerService + 4 LedgerAccountRepository + 2 smoke + 7 WalletService + 13 ReservationService + 1 — wait, recount: 6+7+4+2+7+13 = 39. **Correction: S6 handoff said 40, actual verified total from the green run was 39** (rewards-service "Tests run: 39"). Corrected here — apologies for yet another off-by-one; going forward treat the Maven-reported "Tests run: N" line as ground truth over any count I state in prose.
- rewards-service S7 additions (not yet run — verify locally):
  - ConditionTest: 9 tests
  - RewardActionTest: 2 tests
  - RuleJsonTest: 6 tests
  - RuleEngineTest: 8 tests (pure unit, no DB)
  - RewardCapUsageRepositoryTest: 7 tests (Testcontainers, incl. a 100-thread concurrency test and a RuleEngine+real-cap integration test)
  - S7 total: 32 new tests; rewards-service running total: 71; project-wide running total: 113
  - **Trust the actual `mvn test` output's "Tests run: N" over this number until confirmed.**

## Known issues / TODOs
- `RuleEngine`/`RuleCache`/`RewardRuleRepository`/`RewardCapUsageRepository` are not yet wired as Spring beans anywhere (no `@Configuration` constructs them for the running app) — they're exercised directly in tests only. S9 (transaction state machine, the first real caller) should add that wiring.
- Only `Cap.period = "MONTH"` is implemented; `RuleEngine.periodKeyFor` throws `IllegalArgumentException` for anything else. Extend when a WEEK/DAY cap is actually needed by a rule.
- `Condition`'s EQ/IN operators are text-comparison only, GTE/LTE/BETWEEN are numeric-only (no generic type-aware comparison) — matches every example in the blueprint's own rule schema; revisit only if a future rule genuinely needs e.g. numeric EQ or textual ordering.
- platform-commons is a dependency of rewards-service only; booking-service and payment-simulator still don't depend on it.
- Spring Boot patch version 3.5.0 pinned; bump later if desired.
