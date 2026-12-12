# Money, time and IDs (S2)

Code: `platform-commons` — `money/Money`, `id/Ids`, `time/TimeConfig`. Decisions: ADR-05, ADR-30.

## Money is a `long` of minor units
`Money(long minor, String currency)` stores paise for INR. Arithmetic uses `Math.addExact`, `subtractExact` and `multiplyExact`, so overflow throws `ArithmeticException` instead of silently wrapping. Mixing currencies throws `CurrencyMismatchException`.

Coins are a separate unit: 1 coin = Rs 1 = 100 paise. Coins are also stored as `long`.

### Why not `double`
Binary floating point cannot represent 0.1 exactly: `0.1 + 0.2 == 0.30000000000000004`. In a ledger, that error accumulates across postings and breaks `sum(debit) = sum(credit)` comparisons. Floats are never acceptable for money.

### Why not `BigDecimal`
`BigDecimal` is exact, but:
- `equals` compares scale: `new BigDecimal("1.0").equals(new BigDecimal("1.00"))` is `false`, while `compareTo` returns 0. This is a classic source of bugs in maps and sets.
- It is slower and allocates on every operation.
- It allows fractional paise, which hides rounding decisions instead of forcing one.

`BigDecimal` would win where sub-minor-unit precision is real, such as FX rates and interest accrual. Even there, the convention is to compute in `BigDecimal` and store rounded minor units.

## Basis points and floor rounding
Rates are integer basis points: 1 bp = 0.01%, so 500 bps = 5%. `Money.percentBps(bps)` computes `floorDiv(minor * bps, 10_000)`. Rounding is always down: the platform must never over-credit coins (ADR-05). A worked example: 99 paise at 1% is 0.99 paise, which floors to 0.

Converting paise to coins also floors (`RateBps`, fixed in S9). For example, 1,999 paise of reward earns 19 coins.

## Time is injected
Domain code never calls `Instant.now()`. Every class that needs time takes a `java.time.Clock`. `TimeConfig` publishes `Clock.systemUTC()`, and tests pass `Clock.fixed(...)`. This is what makes the following testable without sleeping:
- coin expiry 12 months out,
- rule effective windows (`effective_from` inclusive, `effective_to` exclusive),
- monthly caps,
- hold TTLs.

The database stores time as `timestamptz` in UTC. JDBC binds `java.sql.Timestamp`, not `Instant`.

Known limitation: rule windows and caps use processing time (the clock at handling), not the event's `occurred_at`.

## IDs: UUIDv7
`Ids.newId(Clock)` produces an RFC 9562 UUIDv7. The layout is a 48-bit Unix millisecond timestamp, the version nibble, 12 random bits, the variant, and 62 random bits.

- **Compared with UUIDv4:** random keys scatter inserts across the B-tree. That causes page splits, fragmentation and cache misses on write-heavy tables. v7 keys arrive roughly in time order, so inserts append to the right edge of the index.
- **Compared with `bigserial`:** a sequence leaks volume (an order id tells a competitor how many orders you have). It also needs a single sequence, and it can't be generated before the insert, or outside the database. Services here generate ids before writing, for outbox events and idempotent retries.
- **Caveat:** within one millisecond, ordering between ids is random. This generator does not use a monotonic counter. Nothing in this codebase relies on strict ordering inside a millisecond. The outbox publisher (S11) orders by the outbox table's `BIGSERIAL id`, not by `event_id`.

## Error model
Domain exceptions (`NotFoundException`, `ConflictException`, `ValidationException`, `InsufficientBalanceException`) are mapped by `GlobalExceptionHandler` to RFC 7807 `ProblemDetail` responses. `CorrelationIdFilter` reads `X-Correlation-Id`, or generates one, and puts it in the MDC.

## Design choices and trade-offs
| Choice | Rejected alternative | When the alternative wins |
|---|---|---|
| `long` minor units | `BigDecimal` | Multi-currency FX and interest accrual, where sub-unit precision is a requirement |
| Floor rounding for rewards | Banker's rounding (half-even) | Rounding that must be unbiased across many customers, such as interest. Here, over-crediting is the risk to avoid |
| Injected `Clock` | Static `Instant.now()` plus sleeping in tests | Never, for domain logic |
| UUIDv7 | `bigserial` | A single database, where compact 8-byte keys matter and volume leakage doesn't |
| UUIDv7 | UUIDv4 | Ids that must not reveal their creation time |
