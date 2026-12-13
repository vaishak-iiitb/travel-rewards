# STATE.md (after S35)

Docs: docs/blueprint.md (architecture/ADRs/DDL), docs/BUILD_PLAN.md (sessions), docs/HANDOFF.md (brief), docs/HANDOFF_AUDIT.md (audit).

## Modules
- platform-commons   Spring-context/web/jdbc library                                   package com.travelrewards.commons
- events-contract    Event envelope, payloads, schema validation (S8, extended S9)     package com.travelrewards.events
- rewards-service    Spring Boot :8081, DB rewards_db (ledger, wallet, reservations, rules, txn state machine) package com.travelrewards.rewards
- booking-service    Spring Boot :8082, DB booking_db: flight search (S15); holds/saga next     package com.travelrewards.booking
- payment-simulator  Spring Boot :8083, DB payment_db: simulated card gateway (S14)     package com.travelrewards.payment
- spend-simulator    CLI: generates + publishes card-txn events to Kafka                package com.travelrewards.spend

## Stack
Java 21, Spring Boot 3.5.0 (parent POM = BOM), Maven multi-module, Spring JdbcClient (no JPA), Flyway, Postgres 16, Kafka (KRaft). Testcontainers only (never H2, never a Kafka mock). No new third-party dependencies in S9.
rewards-service now depends on platform-commons AND events-contract (both 0.1.0-SNAPSHOT). events-contract is not in ~/.m2, so build with the reactor:
`mvn -pl events-contract,platform-commons,rewards-service test` (or `mvn -pl rewards-service -am test`).

## Settled rules (do not re-ask)
Money = long paise; 1 coin = Rs 1 = 100 paise (RateBps floors paise->coins since the S9 fix). FEFO lots. Lock order: txn advisory lock -> wallet row -> lot rows. Clawback = min(requested, available), shortfall reported. Caps apply to every action type; only MONTH caps. Stacking: top-priority matching rule decides (EXCLUSIVE alone, else sum ADDITIVE), ties by ruleId ASC. effective_from inclusive, effective_to exclusive.
Conventions: explicit RowMapper for UUID (rs.getObject); bind java.sql.Timestamp not Instant; COUNT(*)::int; programmatic TransactionTemplate over DataSourceTransactionManager (nested templates on the same DataSource join the outer tx); >~80 concurrent tx need HikariDataSource (max <= 50); CyclicBarrier parties == pool size; Kafka tests use org.testcontainers.containers.KafkaContainer with confluentinc/cp-kafka:7.6.1; static Kafka container shares topics (assert "my messages are present"); Docker Desktop must be running.

## events-contract (com.travelrewards.events)
```
EventEnvelope<T>   record(eventId UUID, eventType, eventVersion int>=1, occurredAt Instant, aggregateType, aggregateId, correlationId, causationId, producer, payload)
EventJsonMapper    INSTANCE: snake_case, NON_NULL on write, unknown fields tolerated, JavaTimeModule, dates as ISO strings
cardtxn/   CardTransactionPayload(externalTxnId, cardId UUID, userId UUID, merchantName, mcc, category, amountPaise long, currency)
           CardTransactionEventTypes: AUTHORIZED/CLEARED/REVERSED/REFUNDED = "card.transaction.<x>"
rewards/   (S9, new)
           RewardsEventTypes: TOPIC "rewards.events.v1", COINS_CREDITED "rewards.coins.credited", COINS_CLAWED_BACK "rewards.coins.clawed_back"
           CoinsCreditedPayload(UUID userId, String externalTxnId, long coins, Instant expiresAt, List<Contribution>) ; nested Contribution(ruleId, ruleVersion, coins)
           CoinsClawedBackPayload(UUID userId, String externalTxnId, long requestedCoins, long clawedBackCoins, long shortfallCoins)
validation/ EventSchemaValidator, SchemaValidationException (hand-rolled; not yet wired into any consumer)
```

## platform-commons (com.travelrewards.commons)
S12: `security/` PemKeys (load/generate/toPem RSA PEM), JwtSupport.encoder(pub, priv, kid) / decoder(pub, clock, issuer, audience, extraValidators...) (RS256 pinned, zero clock skew, iss+aud checked), ServiceTokenIssuer(encoder, clock, serviceName, audience, scopes, ttl).token() (cached until <1/4 TTL left; for booking-service in S17), CurrentUser.id() (UUID from JWT sub), AccessTokenDenylist(redis, clock) (auth:denylist:<jti>, TTL = remaining life, fail-open, OAuth2TokenValidator; moved from rewards after S35, read by rewards + booking).
S13: `idempotency/IdempotentExecutor(IdempotencyService, DataSource, ObjectMapper).execute(scope, key, requestForHash, Supplier<ResponseEntity<?>>) -> ResponseEntity<String>`: key row + effect + stored response in ONE tx (failed action leaves no key; concurrent same key waits then replays); header `Idempotent-Replayed`; only successes stored; 400 IDEMPOTENCY_KEY_REQUIRED/INVALID, 409 IN_PROGRESS, 422 IDEMPOTENCY_KEY_REUSED. `error/BadRequestException` (400). GlobalExceptionHandler also maps @RequestParam constraint failures (HandlerMethodValidationException) to 422 VALIDATION_FAILED + fields.
S12: GlobalExceptionHandler extends ResponseEntityExceptionHandler; ProblemDetail property is `error_code` (was errorCode); 401 UnauthorizedException, 404, 409, 422 (incl. @Valid -> VALIDATION_FAILED + `fields` map with snake_case keys), other DomainException 400, anything else 500 (logged, generic detail).
S11: `OutboxPublisher(JdbcClient, DataSource, OutboxSender, Clock, batchSize)`.publishBatch() (pg_try_advisory_xact_lock leader + FOR UPDATE SKIP LOCKED, id order, stop at first failed send) / cleanup(Duration) / unpublishedCount() / oldestUnpublishedAge() / isPublished(eventId); `OutboxSender` (sync send, throw = not sent); `OutboxRow`.
S25: `ratelimit/` RateLimiter(StringRedisTemplate, Clock, MeterRegistry).tryAcquire(rule, key, Limit, failOpen) -> Decision(allowed, retryAfter, remaining, degraded) (Lua token bucket resources/ratelimit/token_bucket.lua, caller's clock, time never goes back; metric ratelimit.decisions{rule,result=allowed|limited|error}); Limit(capacity, refillPerSecond).perMinute(burst, perMinute); RateLimitFilter(limiter, List<Rule>, mapper, service) ORDER -98, Rule(name, method|null, antPattern, limit, KeyBy USER|CLIENT_IP, failOpen), first match wins, key rl:<service>:<rule>:u:<sub>|ip:<addr>; 429 RATE_LIMITED + Retry-After (s, ceil) + X-RateLimit-Remaining; degraded+denied 503 RATE_LIMITER_UNAVAILABLE. spring-data-redis + micrometer optional deps.
S27: `ratelimit/` SlidingWindowLimiter(redis, Clock, meters).tryRecord(rule, key, member, weight, limit, window, failOpen) -> Decision(allowed, Optional retryAfter, neverFits, used, degraded) (Lua resources/ratelimit/sliding_window.lua: ZSET member->last seen + HASH member->weight under one {hash tag}; a member already in the window is free; metric velocity.decisions). error/TooManyRequestsException(code, msg, Duration|null) -> 429 + Retry-After (s, ceil). Booking: bookings/VelocityRules (distinct cards <= 3 by sha256(token), cash <= 50,000,000 paise by Idempotency-Key, per user per 24h, fail open; 429 VELOCITY_TOO_MANY_CARDS / VELOCITY_CASH_LIMIT, 422 VELOCITY_CASH_LIMIT if one booking > cap), config/VelocityConfig iff booking.velocity.enabled (default true; test yml false); called last in BookingController's fail-fast block. docs/notes/velocity-rules.md, ADR-22 addendum.
`Money` (long minor, percentBps floors), `Ids.newId(Clock)` UUIDv7, `TimeConfig`, error types (`DomainException`, `ConflictException`, `InsufficientBalanceException`, `NotFoundException`, `ValidationException`, `GlobalExceptionHandler`), `CorrelationIdFilter`, `OutboxRepository.append(OutboxRecord)` (+existsByEventId, countUnpublished), `OutboxRecord(eventId, topic, aggregateType, aggregateId, payloadJson[, headersJson])`, `ProcessedMessageRepository.tryInsert`, `IdempotencyService`, `RequestHasher`.

## rewards-service package layout
```
config/   JdbcClientConfig (JdbcClient bean)
ledger/   Journal, Entry, LedgerAccount(+Repository: userCoinsAccount(userId), systemAccount(code,type)), LedgerService.post/tryPost(Journal) idempotent by (source_type, source_id)
wallet/   WalletRepository (lockForUpdate, find, increment/decrement/move...), CoinLotRepository, CoinReservationRepository, CoinLotAllocationRepository,
          WalletService.credit(userId, coins, expiresAt, sourceType, sourceId) -> journalId ; walletOf(userId)
          ReservationService.reserve(userId, amount, bookingRef, expiresAt) (S20: per-ref advisory lock, 409 BOOKING_REF_RELEASED if tombstoned) / commit(reservationId) / release(reservationId) (EXPIRED = no-op since S20) / releaseByBookingRef(ref) -> ReleaseByRefResult(RELEASED|ALREADY_RELEASED|NOTHING_TO_RELEASE + tombstone) (S20) / refundByBookingRef(ref) -> RefundResult(REFUNDED|ALREADY_REFUNDED, reservation) (S27 cancel: COMMITTED->REFUNDED, REDEEM_REFUND journal keyed by ref, exact lots + available restored; 404 RESERVATION_NOT_FOUND, 409 RESERVATION_NOT_REFUNDABLE) / expire(reservationId)->boolean (S11) / clawback(userId, requested, sourceId) -> ClawbackResult(userId, requested, clawedBack, shortfall)
          every status change: lock wallet row, RE-READ reservation, guarded transition, then post (fix bb8e3c1)
          commit refuses now >= expires_at with 409 RESERVATION_EXPIRED (fix eedfc13); CoinReservationRepository.findOptional(id)
rules/    RewardRule, Condition(s), Operator, sealed RewardAction {RateBps(bps), FlatCoins(n)}, RuleEngine(Supplier<List<RewardRule>>, RewardCapUsageRepository, Clock).evaluate(TxnContext, userId) -> EarnDecision(totalCoins, List<RuleContribution(ruleId, ruleVersion, coins)>),
          RuleCache(RewardRuleRepository) .rules()/.refresh(), RewardCapUsageRepository.tryConsume, TxnContext(category, amountPaise, mcc)
txn/      (S9, new)
  TxnStatus {AUTHORIZED, CLEARED, REVERSED, REFUNDED, DECLINED}
  TxnEventType {AUTHORIZED, CLEARED, REVERSED, REFUNDED}; wireName(); static fromWireName(String) throws IllegalArgumentException (null/unknown)
  TransitionResult {APPLIED, DUPLICATE, OUT_OF_ORDER, ILLEGAL}
  TxnTransitions.decide(TxnStatus currentOrNull, TxnEventType) -> Decision(result, next)   pure
  CardTransactionRecord(id, externalTxnId, cardId, userId, merchantName, mcc, category, amountPaise, currency, status, version).withStatus(s)
  CardTransactionRepository(JdbcClient): lockTransactionId, findForUpdate, insertAuthorized(id, payload, authorizedAt), updateStatus, markCleared, recordEvent(...)->boolean, insertEarnDecision, sumEarnedCoins
  UserCardProvisioner(JdbcClient).ensureExists(userId, cardId)      SIMULATION-ONLY
  EarnService(RuleEngine, WalletService, ReservationService, CardTransactionRepository, OutboxRepository, Clock, int coinExpiryMonths): earn(txn, causationEventId)->EarnDecision ; refund(txn, causationEventId)->ClawbackResult|null   (no own transaction: must run inside the handler's)
  HandlingOutcome(TransitionResult result, EarnDecision earn, ClawbackResult clawback) ; HandlingOutcome.of(result)
  CardTransactionEventHandler(CardTransactionRepository, ProcessedMessageRepository, UserCardProvisioner, EarnService, Clock, DataSource).handle(EventEnvelope<CardTransactionPayload>) -> HandlingOutcome   ONE transaction
     first step: processed_messages.tryInsert(CONSUMER="rewards.card-transactions", eventId) -> 0 rows = DUPLICATE; only APPLIED commits (all else rolls back, incl. the dedupe row)
auth/  (S12)
  AuthProperties (auth.*: keys-dir, dev-generate-keys, access-ttl 15m, refresh-ttl 30d, bcrypt-strength 12, issuer travel-rewards, audience travel-rewards-api, service-issuer booking-service, service-audience rewards-service)
  JwtKeys.load(props): user + service key pairs from keys-dir PEM files, or ephemeral when dev-generate-keys
  UserRepository, RefreshTokenRepository (sha256 hash stored, never the token), AccessTokenIssuer (sub=userId, scope user, jti, no PII)
  AuthService register/login (dummy BCrypt on unknown email)/refresh (rotate; reuse of a ROTATED token -> revoke whole family)/logout (revoke family + denylist jti)
  AuthController POST /api/auth/{register,login,refresh,logout}; MeController GET /api/me, GET /api/users/{id} (404 unless caller); InternalPingController GET /internal/ping
  SecurityConfig: user decoder @Primary (+denylist); serviceJwtDecoder; FilterChains (only in servlet web apps): @Order(1) /internal/** needs SCOPE_rewards:reserve (service token), @Order(2) rest needs SCOPE_user; stateless, no CSRF (bearer only)
api/  (S13)
  RewardsApiController  GET /api/wallet {available, reserved, total, expiring_soon_coins (30d), ...}, /api/wallet/lots (FEFO, include_empty, limit<=500), /api/ledger/statement + /api/transactions (keyset cursor, limit 1..100, Page{items, next_cursor always present})
  InternalReservationController  POST /internal/reservations {user_id, amount, booking_ref, ttl_seconds 30..3600 def 900} -> 201; POST /{id}/commit|/{id}/release -> 200; GET /{id}; all POSTs via IdempotentExecutor, scope "svc:<sub>"; BOOKING_REF_CONFLICT 409 if ref reused with other user/amount
  RewardsReadRepository (read-only, never creates rows), Cursor (opaque base64url "v1|e|<entryId>" / "v1|t|<instant>|<uuid>", bad -> 400 INVALID_CURSOR), Page
auth/ProblemAuthHandlers  401 UNAUTHENTICATED / 403 FORBIDDEN as problem+json (keeps WWW-Authenticate)
config/OpenApiConfig  springdoc 2.8.9: /v3/api-docs, /swagger-ui.html (public); schemes user-jwt, service-jwt
config/RewardsWiringConfig  @Bean for every repository/service above + the handler (domain classes stay annotation-free)
messaging/  (S10)
  CardTransactionListener   3 @KafkaListener containers: card-txn-main (concurrency ${rewards.consumer.main-concurrency:3}), card-txn-retry-5s, card-txn-retry-1m; autoStartup ${rewards.consumer.listeners-enabled:true}; manual ack after process()
  CardTransactionProcessor.process(ConsumerRecord) - parse+schema (EventSchemaValidator) -> handler -> route; returns = safe to ack, throws = do not ack
  FailureRouter.route(record, FailureKind, msg, error) -> RetryRouting.Route   sync send to retry/DLQ with RetryHeaders (x-attempts, x-not-before, x-original-*, x-error-*, x-stacktrace)
  RetryRouting.next(kind, prevAttempts, nowMillis, props) pure: hop1 retry.5s, hops 2..max retry.1m, then DLQ; non-retryable -> DLQ
  FailureKind {OUT_OF_ORDER, TRANSIENT (retryable); ILLEGAL_TRANSITION, POISON}
  Backoff(base, max, RandomGenerator).delayMillis(attempt)  exponential, equal jitter
  ConsumerProperties  @ConfigurationProperties("rewards.consumer"): retry5s-delay 5s, retry1m-delay 1m, max-retry-attempts 4, in-process-attempts 3, in-process-base-backoff 200ms, in-process-max-backoff 2s
  ConsumerMetrics  counters rewards.consumer.messages{topic,outcome=applied|duplicate|retried|dead_lettered|deferred}, rewards.consumer.inprocess.retries
  ConsumerFaultInjector  test seam afterEffectBeforeAck(record); no prod bean
  DlqReplayer.replayAll(pollTimeout) -> Result(replayed, byReason)  snapshot replay to x-original-topic, group rewards-dlq-replay; DlqReplayRunner when rewards.dlq.replay=true (make replay-dlq)
jobs/  (S11)
  KafkaOutboxSender (key=aggregate_id, header event-id), CoinExpiryService.expireDue(maxUsers)->Result(users, coins) (EXPIRE journal to SYS:EXPIRED, rewards.coins.expired event),
  ReservationSweeper.sweep(limit)->int, ReconciliationService.run()->Report(ledgerMismatches, lotMismatches, reservationMismatches, unbalancedJournals, expiredUnswept),
  RewardsJobs (@Scheduled: outbox 200ms, expiry 1m, sweeper 30s, reconciliation 02:00 UTC, outbox cleanup 03:30 UTC; runReconciliation() on demand), JobsConfig (@EnableScheduling iff rewards.jobs.enabled, default true)
  metrics: rewards.outbox.unpublished, rewards.outbox.lag.seconds, rewards.outbox.published, rewards.coins.expired, rewards.reservations.swept, rewards.reconciliation.mismatches, rewards.reconciliation.expired_unswept
  MessagingConfig  beans above + DefaultErrorHandler(FixedBackOff 1s, unlimited: only for routing failures) + NewTopic beans (4 card topics, rewards.events.v1 3p)
```
**Consumer contract (S10, done):** ack on APPLIED/DUPLICATE; OUT_OF_ORDER -> retry topic; ILLEGAL -> DLQ; unparseable/schema-invalid/unknown type -> DLQ (POISON); other exception -> 3 in-process attempts with backoff -> retry topic (TRANSIENT).
Rewards events (CoinsCredited, CoinsClawedBack, CoinsExpired) are published from the outbox to rewards.events.v1 (key userId) by the S11 publisher.

## payment-simulator (com.travelrewards.payment) (S14)
```
domain/  PaymentStatus {AUTHORIZED, CAPTURED, VOIDED, REFUNDED, DECLINED}; PaymentTransitions.decide(status, Operation{CAPTURE,VOID,REFUND}) -> Decision(Kind{APPLY,NOOP,ILLEGAL}, next) pure
         Payment record; PaymentRepository (lockReference = pg_advisory_xact_lock(hashtextextended(ref,7)), tombstoneReference, findForUpdate, guarded transition)
         PaymentService(repo, OutboxRepository, ObjectMapper, Clock, authTtl, DataSource): authorize(AuthorizeCommand, chaosDecline) / capture / voidPayment -> VoidResult(VoidOutcome{VOIDED, ALREADY_VOIDED, NOTHING_TO_VOID}, payment|null) / voidByReference / refund / get
         every change writes a webhook event to the outbox (topic "payment.webhooks") in the same tx; tok_decline_<code> declines
api/     PaymentController /payments: POST authorizations (201 | 402 DECLINED), /{id}/capture, /{id}/void (unknown id = 200 NOTHING_TO_VOID), /void-by-reference (tombstones unknown refs), /{id}/refund, GET /{id}; Idempotency-Key on all POSTs (scope "merchant"); PAN-shaped token -> 422 PAN_NOT_ACCEPTED
         ApiKeyFilter: Bearer PAYMENT_API_KEY on /payments, /admin (off + WARN when unset)
chaos/   ChaosSettings(latency_ms, error_pct, decline_pct, drop_response_pct, drop_response_hold_ms, duplicate_webhook_pct, seed); ChaosEngine (3 draws/request, fixed order; webhook RNG separate); GET/PUT /admin/chaos, POST /admin/chaos/reset
webhook/ WebhookSender (OutboxSender over RestClient, Webhook-Id header, duplicate on chaos); PaymentConfig.Webhooks polls OutboxPublisher only when payment.webhook.url (env PAYMENT_WEBHOOK_URL) is set
```
Env: DB_URL/DB_USER/DB_PASSWORD, PAYMENT_API_KEY, PAYMENT_WEBHOOK_URL. Depends on platform-commons now. Docs: docs/api/payments.md, docs/notes/payments-domain.md, ADR-19.

## booking-service (com.travelrewards.booking) (S15-S22)
```
flights/ FareTemplate.DEFAULT (ECONOMY Q30 x1.0 / M40 x1.4 / Y50 x2.0, PREMIUM_ECONOMY W18 x2.5, BUSINESS J12 x5; base = Rs35/min rounded to Rs10)
         FlightSeeder(JdbcClient, DataSource, Clock, ZoneId, fares).seed(from, days) -> Result(instancesCreated, bucketsCreated)  idempotent (ON CONFLICT DO NOTHING; never resets seats)
         FlightSearchRepository.find(origin, destination, from, to, cabin) -> List<FareRow>   (SQL constant used by the EXPLAIN test)
         FlightSearchService.search(Query(origin, destination, date, cabin, passengers, Sort{PRICE,DEPARTURE,DURATION}, page, size)) -> Results(items: FlightOffer[fares: FareOption], page, size, total_results)
           cache-aside key search:v1:{o}:{d}:{date}:{cabin}; ttl 45s +/- 15s jitter; SingleFlight per key; pax/departed/sort/page applied after cache
         FlightSearchController GET /api/flights/search (public): 422 SAME_ORIGIN_AND_DESTINATION / INVALID_CABIN / INVALID_SORT / DATE_OUT_OF_RANGE / VALIDATION_FAILED
cache/   SingleFlight<T>.run(key, loader)
flights/ SearchCache (moved from cache/ in S25 to break a cache<->flights package cycle; StringRedisTemplate, fail-open, metric booking.search.cache{result=hit|miss|error})
inventory/ (S16) HoldStatus {ACTIVE, CONFIRMED, RELEASED, EXPIRED, CANCELLED (S27)}; Hold(id, fareBucketId, bookingId, quantity, status, expiresAt, hardExpiresAt)
         FareBucketRepository.tryReserve(bucket, n) -> OptionalInt (conditional UPDATE ... WHERE seats_available >= n RETURNING) / restore / seatsAvailable
         HoldRepository: tryInsert (ON CONFLICT booking_id DO NOTHING), confirm(id, now) (ACTIVE and expires_at > now), endActive(id, target) RETURNING, extend (LEAST hard cap), expireDue(now, limit) (SKIP LOCKED)
         HoldService(holds, buckets, Clock, ttl 10m, hardCap 15m, DataSource): findByBooking (S21), create(bookingId, bucketId, qty) (idempotent per booking; 409 SOLD_OUT / HOLD_CONFLICT), confirm -> boolean, release -> boolean, cancelConfirmed(bookingId) -> boolean (S27: CONFIRMED -> CANCELLED + seats back), extend -> Optional<Instant>, expireDue(limit) -> List<Hold> (for the S17 sweeper), get
         InventoryInvariant.violations() -> List<Violation> (invariant 1 as a query)
jobs/    (S22) BookingJobs also: SagaRunner.runDue every booking.saga.run-interval (1s, batch 50, 20 steps), OutboxPublisher (commons) every 500ms with KafkaOutboxSender (copy of rewards'), gauge booking.saga.stuck (stuck-after 15m)
         (S17) HoldSweeper(holds, batchSize, maxBatches, MeterRegistry).sweep() -> int: batches of expireDue until a short batch or maxBatches; metrics booking.holds.swept (counter), booking.holds.sweep.duration (timer)
         BookingJobs (@EnableScheduling, iff booking.jobs.enabled, default true): sweeps every booking.hold.sweep-interval (5s), batch 100, max 20 batches; gauge booking.holds.active
auth/    (S18) AuthProperties(keysDir ops/keys, devGenerateKeys, issuer travel-rewards, audience travel-rewards-api); UserTokenKeys.load (user-jwt-public.pem only; dev mode = ephemeral pair)
         SecurityConfig: JwtDecoder userJwtDecoder (JwtSupport.decoder + commons AccessTokenDenylist, booking.auth.denylist-enabled default true); one chain: GET /api/flights/search + health/info + api-docs public, rest SCOPE_user; ProblemAuthHandlers (copy of rewards')
rewards/ (S18) RewardsWalletClient.availableCoins(userToken) -> OptionalLong; HttpRewardsWalletClient (GET {booking.rewards.base-url}/api/wallet, forwards the user token, connect 500ms / read 1500ms; 401 -> UnauthorizedException; anything else -> empty + counter booking.rewards.wallet.unavailable)
clients/ (S20) RemoteResult<T> = Ok(value) | Rejected(status, errorCode, detail) | Unavailable(reason, maybeExecuted)
         ResilientHttp(name, baseUrl, ResilienceSettings, mapper, meters).post(op, path, body, headers, parse, okStatuses...): Retry(CircuitBreaker(Bulkhead(call))), Resilience4j 2.3.0;
           retries 5xx/408/429/I-O/IDEMPOTENCY_KEY_IN_PROGRESS only; 4xx -> Rejected (not retried, not counted); HTTP/1.1; maybeExecuted sticky across attempts; metrics booking.client.call{client,op,result}, booking.client.breaker.transition{client,to}
         ResilienceSettings.defaults(): connect 500ms, read 2s, 3 attempts from 100ms x2 jitter 0.5, breaker 20/10/50%/10s, bulkhead 10 + 50ms wait
         RewardsClient (reserve(userId, coins, ref, ttlSeconds, key), commit, releaseByBookingRef, refundByBookingRef (S27)) / HttpRewardsClient (ServiceTokenIssuer: iss booking-service, aud rewards-service, scope rewards:reserve)
         PaymentClient (authorize: 402 -> Ok(DECLINED), capture, voidByReference, findByReference, refund (S27)) / HttpPaymentClient (Bearer booking.payment.api-key)
auth/    (S20) ServiceTokenKeys.load (service-jwt-private.pem + public; dev mode ephemeral)
saga/    (S19) BookingStep {HOLD_INVENTORY, RESERVE_COINS, AUTHORIZE_PAYMENT (COMPENSABLE), ISSUE_TICKET (PIVOT), COMMIT_COINS, CAPTURE_PAYMENT (RETRIABLE), REFUND_PAYMENT, REFUND_COINS, RELEASE_SEATS (CANCEL, S27)}, forward()/cancellation(); StepKind +CANCEL
         SagaState: STARTED, INVENTORY_HELD, COINS_RESERVED, PAYMENT_AUTHORIZED, TICKETED, COINS_COMMITTED, CONFIRMED | COMPENSATING_PAYMENT, COMPENSATING_COINS, COMPENSATING_INVENTORY, COMPENSATED | CANCELLING_PAYMENT, CANCELLING_COINS, CANCELLING_INVENTORY, CANCELLED (S27) (step(), direction() FORWARD/COMPENSATE/CANCEL, terminal())
         SagaTransitions.next(state, Event{DONE, FAILED, EXHAUSTED}) pure: FAILED -> compensate from previous step; EXHAUSTED (compensable only) -> compensate this step too; illegal after pivot / while compensating / while cancelling; cancel(CONFIRMED) -> CANCELLING_PAYMENT (S27)
         SagaStep {id(), applies(ctx), execute(ctx), compensate(ctx)}; StepResult = Done(context additions) | Retry(reason) | Failed(reason); exceptions = Retry
         SagaContext(sagaId, bookingId, attempt, values): getLong/getString/getUuid, idempotencyKey(op) = "saga-<id>-<op>"
         SagaBackoff(base, cap, RandomGenerator).delay(attempt): exponential, equal jitter
         SagaRepository: find, findIdByBooking, claim(id, version, now, leaseUntil) (version AND next_retry_at <= now), record(... claimedVersion) (version-guarded), log, finishBooking (PENDING -> CONFIRMED|FAILED), finishCancellation (CANCELLING -> CANCELLED), reopenForCancellation(bookingId, state, now), due(now, limit) (terminal = CONFIRMED/COMPENSATED/CANCELLED)
         SagaOrchestrator(repo, steps, backoff, clock, ds, lease, maxAttemptsBeforeCompensating, meters).advance(id) -> Outcome{ADVANCED, RETRY_SCHEDULED, NOTHING_TO_DO, LOST}; runUntilWaiting(id, max) -> SagaState
           claim tx (+STARTED log) -> step outside tx -> record tx (+outcome log, booking status on terminal); metrics booking.saga.step{step,direction,result}, booking.saga.finished{state}
         SagaRunner.runDue(limit, maxSteps); SagaKickoff(orchestrator, pool, maxSteps).start(sagaId) (bounded pool, refuses when full -> runner)
         SagaFinishListener.finished(saga, terminal, ctx, at): called in the record tx iff finishBooking flipped PENDING (finishBooking -> boolean since S22)
         SagaRepository.countStuck(createdBefore) (unfinished sagas of bookings older than that)
saga/steps/ (S21) HoldInventoryStep(HoldService): create; SOLD_OUT/HOLD_CONFLICT -> Failed; adds hold_id; compensate = release(findByBooking)
         ReserveCoinsStep(RewardsClient): applies iff coins > 0; ttl 3600s; INSUFFICIENT_BALANCE -> Failed INSUFFICIENT_COINS; Unavailable -> Retry; adds reservation_id; compensate = releaseByBookingRef (key release-coins)
         AuthorizePaymentStep(PaymentClient, HoldService, extendHoldBy 5m): applies iff cash > 0; extends the hold first (gone -> Failed HOLD_EXPIRED); DECLINED -> Failed "PAYMENT_DECLINED: <code>"; adds payment_id; compensate = voidByReference (key void-payment)
         IssueTicketStep(JdbcClient, HoldService, Supplier<String> pnrs, Clock, DataSource): the pivot, one tx: booking row FOR UPDATE (PNR present -> Done, idempotent) -> holds.confirm (false -> Failed HOLD_EXPIRED / HOLD_<status>)
           -> PNR under a PROPAGATION_NESTED savepoint, 10 draws on DuplicateKey -> tickets per passenger by seq, '999'+lpad(nextval(ticket_no_seq),10) ON CONFLICT DO NOTHING; adds pnr
         CommitCoinsStep(RewardsClient) (S22): iff coins > 0; commit(reservation_id, key commit-coins); Rejected -> Failed (post-pivot: retried)
         CapturePaymentStep(PaymentClient) (S22): iff cash > 0; capture(payment_id, key capture-payment); Ok+CAPTURED -> Done
         RefundPaymentStep (iff cash; refund(payment_id, key refund-payment)), RefundCoinsStep (iff coins; refundByBookingRef, key refund-coins), ReleaseSeatsStep (holds.cancelConfirmed) (S27; retried until done)
         PnrGenerator: 6 chars Crockford base32 (no I L O U), SecureRandom
bookings/ (S18) BookingStatus {PENDING, CONFIRMED, FAILED, CANCELLING, CANCELLED}; CreateBookingRequest(fare_bucket_id, passengers[1-9]{first_name,last_name,dob,gender M|F|X}, coins_to_use, card_token)
         BookingService(repo, ObjectMapper, Clock): quote(req) -> Quote(fare, passengers, totalPaise, coins, cashPaise) (FARE_NOT_FOUND, FLIGHT_DEPARTED, SOLD_OUT advisory, COINS_EXCEED_FARE, CARD_TOKEN_REQUIRED/INVALID_CARD_TOKEN/PAN_NOT_ACCEPTED);
           create(userId, key, req, quote) -> BookingView (booking + passengers(seq) + saga_instances(state "STARTED", context {user_id, fare_bucket_id, quantity, total_paise, coins, cash_paise, card_token?}); joins the caller's tx); get (owner-only, 404 BOOKING_NOT_FOUND); list (keyset)
         BookingRepository: findFare, find(id, userId) with passengers + timeline (saga_step_log), page(user, cursor) over idx_bookings_user; BookingCursor "v1|b|createdAt|id"
         BookingController: POST /api/bookings (202 + Location; IdempotentExecutor scope "user:"+sub; coin pre-check via RewardsWalletClient outside the tx, skipped if executor.isCompleted; 409 INSUFFICIENT_COINS), GET /api/bookings/{id}, GET /api/bookings?limit&cursor
         (S27) BookingCancellation(jdbc, sagas, Clock, ds).cancel(bookingId, userId) -> Result(sagaId, started): booking FOR UPDATE; CONFIRMED + before departure -> CANCELLING + saga re-opened; CANCELLING/CANCELLED -> started=false; 409 BOOKING_NOT_CANCELLABLE / BOOKING_DEPARTED; POST /api/bookings/{id}/cancel -> 202
         (S22) BookingEvents implements SagaFinishListener: outbox booking.confirmed / booking.failed / booking.cancelled (S27) on booking.events.v1 (key booking id, causation_id = saga id)
         BookingController kicks off the saga after a 202 iff booking.saga.kickoff-enabled (tests: false)
config/  BookingConfig: ZoneId bookingZone (booking.seed.zone, Asia/Kolkata), beans above; Seeding (ApplicationRunner + daily cron 00:15 IST) iff booking.seed.enabled (default true; tests set false)
```
Env: DB_URL/DB_USER/DB_PASSWORD, REDIS_HOST/REDIS_PORT, AUTH_KEYS_DIR (user public + service key pair), REWARDS_BASE_URL, PAYMENT_BASE_URL, PAYMENT_API_KEY. Docs: docs/api/booking-search.md, docs/api/booking.md, notes search-and-caching / inventory-concurrency / hold-expiry / api-idempotency, ADR-17, ADR-18, ADR-26. Demo: scripts/demo-booking.sh.

## Observability (S24, ADR-24)
All 3 services: micrometer-registry-prometheus, `/actuator/prometheus` (public), tag application=<name>, percentiles-histogram for http.server.requests and booking.saga.step.duration; profile `json-logs` = Boot structured logging (logstash). commons `UserIdMdcFilter` (@Order -99, MDC userId = token sub). Booking: `jobs/BookingMetrics` (gauges booking.holds.active, booking.saga.stuck, booking.saga.in_flight, booking.outbox.unpublished, booking.outbox.lag.seconds; registered on every instance), SagaOrchestrator MDC sagaId/bookingId + Timer booking.saga.step.duration{step,direction,result}, "booking accepted" INFO line (ids only), CreateBookingRequest/PassengerInput toString redacted. Rewards: WalletRepository(jdbc, meters) Timer rewards.wallet.lock.wait. Payment: PaymentService(..., meters) counter payment.operations{type} after commit.
ops/: prometheus/prometheus.yml (5s scrape of host :8081-8083), prometheus/alerts.yml (SagaStuck, ReconciliationMismatch, OutboxLagHigh, HighErrorRate, ConsumerLagHigh), grafana provisioning + dashboards services-red.json, business-saga.json (generated; every query validated against live Prometheus 2026-12-13). `make obs-up` / `obs-down` (compose profile obs). Tracing: documented only.

## Security & rate limiting (S25, ADR-22, ADR-25)
RateLimitConfig per service (`<svc>.ratelimit.enabled`, default true; false in rewards/booking test yml; limits `<svc>.ratelimit.<rule>.burst|per-minute`). rewards: login (burst 10, 10/min) and register (5, 5/min) per IP, fail CLOSED; /api/** per user 120 burst/1200 min, fail open; /internal not limited. booking: create-booking per user 10/10, search per IP 60/600, /api/** per user 120/1200, all fail open. Security headers (all chains): Spring defaults + Referrer-Policy no-referrer + CSP `default-src 'none'; frame-ancestors 'none'` on /api/** and /internal/**.
ArchitectureTest (ArchUnit core 1.4.1 from Jupiter @Tests; the junit5 engine ran 0 rules) in commons (5), rewards/booking/payment (7 each): no wall clock (incl. Ids.newId()), no @Autowired fields, no JPA, *Transitions free of Spring/JDBC, no other-service packages, controllers without JdbcClient, no package cycles.
Edge: ops/nginx/nginx.conf (`make edge-up`, compose profile edge, :8080 -> host 8081/8082; /internal, /admin, /actuator, /payments 404; limit_req per IP; 64k body; XFF overwritten; services behind it need SERVER_FORWARD_HEADERS_STRATEGY=native). OWASP: `mvn -Powasp verify -DskipTests` (dependency-check 13.0.0 aggregate, CVSS>=7 fails, ops/owasp-suppressions.xml), CI .github/workflows/dependency-scan.yml (weekly/pom changes/manual, NVD_API_KEY secret); never run to completion locally.

## Load tests (S26; docs/benchmarks.md, docs/notes/performance.md)
load-tests/ k6: search.js, create-booking.js (POLL=0 = POST only), lib/common.js (SCENARIO smoke|constant|ramp|spike|soak, RATE, open-model executors; smoke = behaviour thresholds only). scripts/: services.sh start|stop (3 jars, profile `loadtest` = raised rate limits, own PIDs and logs in .run/; `make run`/`make stop` = same with the default profile), loadtest-prepare.sh (USERS with coins -> load-tests/.data/users.json, gitignored), saga-latency.sh (server-side saga percentiles), bench-spend.sh (simulator -> processed_messages rate). booking `booking.search.cache-enabled` (default true). CI job load-smoke (k6 smoke vs real jars; not yet run on GitHub).
Measured 2026-12-13 (M1 8 GiB, everything on one machine, swapping): search p95 2.5-3 ms up to 2000/s, cache on vs off at 1000/s = 765 vs 59,792 booking_db commits, Postgres CPU 1% vs 14%; bookings fine to 40/s (accept p95 31 ms, saga p95 178 ms server-side), saturate between 40 and 60/s and degrade (19-22 sagas/s at 60/s offered: overflow goes to the serial recovery runner); spend consumer 328 events/s. Invariants held after ~24k bookings.

## Docs (S32)
README (pitch, invariants table, quick start with make run, measured results, limitations), docs/architecture.md (Mermaid), docs/adr/ADR-01..31 complete, docs/runbook.md (per alert, SQL checked against live schemas), docs/repo-structure.md, docs/api/README.md (index), docs/glossary.md. Fresh-clone check -> fix f2d107e (make run/stop). Interview notes in docs/interview/ (S33: Java/Spring/DB; S34: distributed systems; S35: project defense, system design, STAR stories, resume.md; index + cheat sheet in docs/interview/README.md). Not done: tracing (ADR-24 stretch), S28-S31 Flutter (not installed), S27 Debezium CDC and async saga transport (velocity rules and the cancellation saga are done). docker-compose pins `name: travel-rewards`: a clone shares the containers and the pgdata volume.

## e2e-tests (S23; Maven profile `e2e`, not in the default build)
`make e2e` = make build + `mvn -B -Pe2e -pl e2e-tests test`. No dependency on project modules (HTTP + JDBC only).
support/: Stack (Testcontainers Postgres w/ ops/postgres/init.sql, cp-kafka 7.6.1, redis:7; the 3 jars as processes on free ports; fresh keys under target/e2e/keys; booking saga timings shortened via args), ServiceProcess (start/kill=SIGKILL/freeze=SIGSTOP/thaw/restart, logs target/e2e/logs), Api (register/login, earn via spend-simulator jar, wallet, freshBucket(seats), book, awaitOutcome, awaitStepStarted (step log), chaos/chaosOff), Invariants.assertAll (quiesce, 6 invariants across 3 DBs, appends target/e2e-report.md), Db, Wait, Keys.
Scenarios: E01 happy/decline/too many coins; E02 lost authorize response, 503 storm, random declines; E03 rewards down, Kafka paused; E04 kill -9 booking at reserve/authorize/commit/capture, rewards mid-reserve, payment mid-authorize; E05 10 buyers / 3 seats / coins for 2; E99 checker self-test (4 tamperings).
Kept run: docs/e2e-report.md (19 tests green, 190 s wall for `make e2e`, Apple M1 8 GiB, 2026-12-13). Latest: 21 green incl. E06CancellationTest (cancel + booking killed mid-refund), Maven total 05:07, 2026-12-14; Invariants knows CANCELLED (hold CANCELLED, reservation + payment REFUNDED, 2 events).

## DB / Flyway
rewards: V001 (outbox, processed_messages, idempotency_keys), V002 (full rewards schema), V003 (3 seed rules: travel-5x, base-1x, welcome-bonus), V004 (refresh_tokens: family_id, token_hash UNIQUE, status ACTIVE/ROTATED/REVOKED), V005 (keyset indexes ledger_entries(account_id, id), card_transactions(user_id, authorized_at DESC, id DESC), earn_decisions(card_transaction_id); drops the two indexes they replace), V006 (released_booking_refs tombstones), V007 (idempotency purge index), V008 (processed_messages.processed_at index), V009 (coin_reservations status + REFUNDED). payment: V001, V002 (payments: merchant_ref UNIQUE, status CHECK, decline_code iff DECLINED; voided_references tombstones). booking: V001, V002 (full blueprint 5.6 schema: flight_schedules/instances, fare_buckets, bookings, holds, passengers, tickets, saga_instances, saga_step_log, payment_attempts), V003 (14 TR schedules with fixed UUIDs), V004 (passengers.seq, UNIQUE (booking_id, seq), drops idx_passengers_booking), V005 (saga_state_known CHECK, step outcomes CHECK STARTED/SUCCEEDED/SKIPPED/FAILED/RETRYING, append-only trigger on saga_step_log, idx_saga_due over CONFIRMED/COMPENSATED), V006 (ticket_no_seq from 1000000, bookings_pnr_format CHECK Crockford 6), V007 (idempotency purge index), V008 (S27 cancel: saga states + CANCELLING_*/CANCELLED, step_log direction CANCEL, bookings CANCELLING, holds CANCELLED, idx_saga_due).
Seed outcomes at clock 2026-06-15: AIRLINE 20,000p -> 10 coins; DINING 50,000p -> 105; GROCERY 10,000p -> 1; GROCERY 99p -> 0.

## Outbox events produced (S9; published to Kafka by S11; booking S22, see booking-service)
Topic `rewards.events.v1`; envelope eventId = Ids.newId(clock), aggregateType "coin_wallet", aggregateId = userId (Kafka key), correlationId = externalTxnId, causationId = incoming card event id, producer "rewards-service"; outbox.payload = full envelope JSON.

## Kafka topics
Names in events-contract `CardTransactionTopics` (MAIN, RETRY_5S, RETRY_1M, DLQ). `card.transactions.v1` (6p), `card.transactions.retry.5s` (6p), `card.transactions.retry.1m` (6p), `card.transactions.dlq` (1p), `rewards.events.v1` (3p, published by the outbox publisher; types credited / clawed_back / expired), `booking.events.v1` (3p, booking-service NewTopic bean in BookingJobs; types booking.confirmed / booking.failed / booking.cancelled, key booking id; no consumer yet). Created by rewards-service NewTopic beans and by spend-simulator's `KafkaTopics.ensureExist`. Consumer group `rewards-service`; DLQ replay group `rewards-dlq-replay`. Headers: docs/event-contracts.md.

## Infra (docker-compose)
postgres:16 host 5433 (rewards_db, booking_db, payment_db); redis 6379; kafka (apache/kafka:3.9.0) localhost:9092 / kafka:19092; kafka-ui http://localhost:8090. Make targets: up, down, reset, logs, ps, build, test, verify, verify-env, simulate (ARGS="...", incl. --user-ids=<uuid>,...), replay-dlq, keys (scripts/gen-keys.sh -> ops/keys, gitignored), obs-up/down, edge-up/down, e2e. rewards-service env: DB_URL, DB_USER, DB_PASSWORD, KAFKA_BOOTSTRAP_SERVERS (default localhost:9092), REDIS_HOST/REDIS_PORT, AUTH_KEYS_DIR (default ops/keys), AUTH_DEV_GENERATE_KEYS (default false). JSON over HTTP is snake_case, nulls omitted.

## Tests (Maven's own "Tests run" line is the truth)
Verified 2026-12-14 after the S27 cancellation saga, `mvn -B verify` green: platform-commons 100, events-contract 18, rewards-service 210, booking-service 171, payment-simulator 47, spend-simulator 14 = 560. Cancellation added: ReservationServiceTest +3 (refund, refusals, racing refunds), RewardsApiIntegrationTest +1, SagaTransitionsTest +12, SagaRecoveryTest +4 (crash around each cancel step x2, policy, double cancel), BookingApiIntegrationTest +1 (and +1 denylist), PaymentReconciliationTest (CANCELLED rule).
S27 added: SlidingWindowLimiterTest 8, GlobalExceptionHandlerTest +1 (429), VelocityIntegrationTest 5. S26 added: SearchCacheSwitchTest 1.
S25 added: RateLimiterTest 6, LoginRateLimitIntegrationTest 2, booking RateLimitIntegrationTest 4, ArchitectureTest 5+7+7+7.
S21 added SagaStepsTest 10; S22 added SagaRecoveryTest 7; S23: e2e-tests 19 (separate, `make e2e`, not counted above); S24: ObservabilityIntegrationTest 3, AuthIntegrationTest +2, PaymentApiIntegrationTest +1 (crash before/after every forward step and compensation, post-pivot retries, expired reservation -> stuck, 20 concurrent runners). Fakes: saga/steps/FakeRewards, FakePayments.
S19 added: SagaTransitionsTest 32 (29-row table), SagaBackoffTest 2, SagaOrchestratorTest 16 (fake steps, Postgres, Hikari 8 / barrier 8).
S18 added: BookingApiIntegrationTest 15 (HTTP + Postgres + Redis, real RS256 tokens, fake wallet), HttpRewardsWalletClientTest 4 (JDK HttpServer stub), IdempotentExecutorTest +1 (isCompleted), RequestHasherTest +1 (java.time regression).
S17 added: HoldExpiryTest 5 (fake-clock expiry, extend, batch limit, 8 concurrent sweepers on 600 holds, expiry-vs-confirm race x1000).
S16 added: HoldServiceTest 8 (500 concurrent holds on 30 seats, Hikari 50, CyclicBarrier 50).
S15 added: FlightSeederTest 4 (incl. EXPLAIN index check), FlightSearchIntegrationTest 8, SingleFlightTest 3, SearchCacheFailOpenTest 1, TtlJitterTest 3.
S14 added: PaymentTransitionsTest 17, PaymentApiIntegrationTest 15, PaymentWebhookIntegrationTest 3.
S13 added: RewardsApiIntegrationTest 12 (HTTP + Postgres + Redis), IdempotentExecutorTest 7, ReservationServiceTest +1 (expired commit), SpendEventSequenceGeneratorTest +2 (--user-ids).
S12 added: AuthIntegrationTest 13 (Postgres + Redis containers, MutableClock), JwtSupportTest 7, GlobalExceptionHandlerTest 5. Tests use auth.dev-generate-keys=true (src/test/resources/config/application.yml).
S10 added: RetryRoutingTest 10, BackoffTest 5, CardTransactionProcessorTest 10, CardTransactionConsumerIntegrationTest 8 (Testcontainers Kafka cp-kafka:7.6.1 + Postgres, ~40s).

## Known issues / TODOs
- Rule windows and cap periods use processing time (Clock), not the event's occurred_at; replaying history is judged by today's rules.
- Earn amount comes from the AUTHORIZED event's stored amount; a CLEARED with a different amount is not applied.
- idempotency_keys: COMPLETED rows purged after 7d (IdempotencyKeyCleanup, nightly 03:45 UTC, all 3 services; V007/V007/V003 partial index). Booking maps a purged-key retry to 409 IDEMPOTENCY_KEY_EXPIRED. Outbox: published rows deleted after 7d in all 3 services (OutboxRepository.deletePublishedBefore in booking BookingJobs and payment PaymentConfig.Housekeeping, cron outbox.cleanup-cron; payment.jobs.enabled). processed_messages: rows older than 30d purged nightly 04:00 UTC in rewards (ProcessedMessageRepository.deleteProcessedBefore, rewards.jobs.processed-messages-retention, V008 index); a later redelivery is still refused by the txn state machine (regression test in CardTransactionEventHandlerTest).
- IdempotentExecutor suits local-DB actions only; booking's saga (remote calls) needs a stored-phase variant (S19/S20). IdempotentExecutor.isCompleted lets a controller skip a remote pre-check on replay.
- The replayed 202 body is the original (PENDING) by design; GET shows the live status.
- A coin reservation (3600s) or authorization (7d) that expires before commit/capture leaves the saga retrying forever and counted in booking.saga.stuck; resolution is manual (notes/saga-recovery.md).
- Rate limits are fixed per rule (S25), not adaptive load shedding; breaker/bulkhead settings are ADR-23 defaults, not tuned.
- Saga throughput degrades past saturation (S26): kick-off pool overflow (queue 256) falls to the recovery runner, which runs due sagas serially. Parallel recovery runner done (booking.saga.runner-threads, default 4; 21.7-23.7 -> 29.9-32.9 sagas/s at 60/s offered, docs/benchmarks.md); next: booking Hikari pool sizing. Each needs a before/after measurement. The 5-min soak at 20/s was inconclusive (machine swapping); re-run on a quiet machine.
- Spring's JdkClientHttpRequestFactory reports a read timeout as ResourceAccessException or a bare CancellationException (fix 22dccde); S20's clients must treat both as an ambiguous timeout.
- Hold expiry lags by up to one sweep interval (5s) past expires_at; confirm refuses at expires_at regardless, so the lag only delays seats returning to sale.
- Flake seen once (2026-12-13): a Testcontainers Postgres connection failed during SSL setup at container start (OutboxPublisherTest.setUp); the rerun passed. Watch for recurrence.
- booking and payment rely on Boot's auto-configured JdbcClient (rewards defines its own bean). Booking validates rewards-issued user JWTs since S18.
- Search stampede guard is per JVM; schedules are IST-only.
- Payment reconciliation (report-only): booking jobs/PaymentReconciliation(jdbc, PaymentClient, clock, limit).run(lookback, settle) -> Report(checked, unchecked, mismatches); nightly 02:15 UTC (booking.reconciliation.cron), gauges booking.reconciliation.payment_mismatches/_unchecked; PaymentClient.findByReference -> RemoteResult<Optional<Payment>> (ResilientHttp.get); payment GET /payments/by-reference/{ref}, gauge payment.authorizations.expired_uncaptured.
- Payment webhooks: signed when payment.webhook.secret (PAYMENT_WEBHOOK_SECRET) is set (commons security/WebhookSignature: `Webhook-Signature: t=<s>,v1=<hex HMAC-SHA256(secret, t.body)>`, verify(secret, header, body, now, tolerance), constant-time); unsigned + WARN when unset; no receiver in booking yet. Partial capture/refund not supported; void-by-reference tombstones never expire.
- Kafka test image (cp-kafka) differs from the compose image (apache/kafka); intentional, documented in kafka-fundamentals.md.
- EventSchemaValidator is wired into the rewards consumer, not into the simulator (producer).
- Consumer under a DB outage: each attempt can block for Hikari's 30s connection timeout; 100-record batches can then exceed max.poll.interval.ms -> rebalance + redelivery (safe, noisy). See docs/notes/consumer-reliability.md.
- Spring Boot 3.5.0 pinned.
- Test shutdown noise (since S11): the scheduled outbox poll can fire after the Postgres container stops ("rollback exception" log), and a surefire fork waits 30s for a lingering non-daemon thread. No test fails; not yet chased.
- Denylist (rewards + booking, shared Redis) fails open: if Redis is down, a logged-out access token stays valid until it expires (max 15 min). Refresh tokens are still revoked in Postgres.
