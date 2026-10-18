# Rule engine (S7)

## Rules as data, evaluated by a small Java engine
ADR-09's choice: rules live in `reward_rules` as JSONB (conditions, action,
cap), not as `if/else` branches in Java. A new campaign - "5x airline
spend over Rs 100, capped at 2000 coins/month" - ships as an `INSERT`
(this session's `V003__reward_rules_seed.sql`), not a deploy. The trade-off
is a custom evaluator to own and test (versus Drools, which is powerful but
heavy to explain and defend in an interview, or SpEL stored in the DB,
which is a straightforward code-injection vector since the "code" is
untrusted, mutable config).

## Three named design patterns, as ADR-09 calls for
- **Strategy** (`ConditionEvaluator` per `Operator`, registered in
  `ConditionEvaluators`): adding a new operator means adding one new
  `ConditionEvaluator` to the registry, not touching `Condition` or
  `RuleEngine`.
- **Specification** (`Condition.test`, `RewardRule.matches`): each
  condition and each rule are independently askable "does this match?"
  predicates, composed (all conditions ANDed) rather than hand-rolled
  boolean logic scattered through the engine.
- **(Lightweight) Chain of Responsibility**, for stacking resolution: the
  engine walks the priority-sorted list and the first rule's `Stacking`
  decides how the rest of the chain is treated (stop at one, or keep
  summing) - see the policy below.

## The stacking resolution policy (the one genuinely ambiguous part of the schema)
`stacking` is a column on *each rule*, not a global switch - so a matching
set can mix EXCLUSIVE and ADDITIVE rules, and the schema alone doesn't say
how to combine them. Two policies were considered:

1. **Chosen**: look only at the single highest-priority matching rule. If
   it's EXCLUSIVE, it alone contributes - full stop, nothing else is even
   considered. If it's ADDITIVE, every matching rule flagged ADDITIVE
   (at any priority) sums; any EXCLUSIVE rule present but not on top is
   simply skipped, because its exclusivity claim only matters when it
   *is* the top match.
2. **Rejected**: tiered additive - group matching rules by priority level,
   and once an EXCLUSIVE "tier" is found, apply it alone; otherwise sum
   every ADDITIVE tier from highest to lowest. This is more expressive
   (a mid-priority ADDITIVE tier could "win" over a lower EXCLUSIVE one in
   a more layered way) but is a materially more complex rule to explain to
   a non-engineer setting up a campaign, and the blueprint's own wording
   ("EXCLUSIVE: highest priority wins alone; ADDITIVE: all matching rules
   sum") maps onto policy 1 more directly.

Priority ties are broken deterministically - sort by `(priority DESC,
ruleId ASC)` - rather than treated as a configuration error. Rules are
data edited by non-engineers (ADR-09); failing an entire user's earn
because two campaigns were accidentally given the same priority is a worse
outcome than picking the lower `ruleId` and moving on. A separate
validation/lint pass on rule upload (not built this session - no rule-write
API exists yet) would be the right place to warn about the tie, rather than
making it a hard runtime failure for every transaction that happens to
match.

## Caps apply uniformly to every action type
`reward_cap_usage` is keyed by `(user_id, rule_id, period_key)` - it is a
property of the *rule*, not of whether that rule's action happens to be
`RateBps` or `FlatCoins`. A `FlatCoins` "welcome bonus" that could fire
without limit is exactly the kind of bug a cap exists to prevent, so
`RuleEngine.evaluate` sends every rule with a non-null `cap` through the
same `RewardCapUsageRepository.tryConsume` path regardless of its action
type.

## Atomic partial-grant caps, in one SQL statement
`tryConsume` grants `min(requested, max - alreadyUsed)`, clamped to zero,
using a CTE with `FOR UPDATE` plus a single `UPDATE ... RETURNING`:
the row is locked and read in the CTE, the grant amount is computed
server-side from that locked read, and the same statement both applies the
update and returns exactly how much was granted - no read-then-decide gap
in Java for a concurrent caller to land in. This is the same shape of
"do the whole decision inside one atomic statement" the project already
used for fare-bucket inventory (ADR-17) and reservations (S6), applied
here to a third kind of shared, contended counter.
`concurrentCapConsumptionNeverExceedsMax` proves it the same way: 100
threads each requesting 1 coin against a cap of 50 - exactly 50 succeed,
proven by summing what every thread actually received, not just by
checking the final `used` column (which alone wouldn't catch a bug where
two threads both successfully grant overlapping amounts that happen to sum
correctly by coincidence).

## Effective window: inclusive start, exclusive end
`effectiveFrom <= now && (effectiveTo == null || now < effectiveTo)`. A
rule effective "from 1 Jan" should apply exactly at the instant of 1 Jan
(inclusive start - a campaign starting at midnight should fire at
midnight, not one tick later). A rule effective "until 31 Dec 23:59:59"
transitioning to a successor rule should not have both rules match at the
exact boundary instant (exclusive end) - otherwise two EXCLUSIVE rules at
the handover instant could both claim to match, and which one the engine
picks would depend on priority/ruleId tie-breaking rather than the
campaign's intended end date.

## Design choices and trade-offs
| Decision | Chosen | Rejected | Why the alternative would win |
|---|---|---|---|
| Rule format | JSONB + custom Java evaluator | Drools, SpEL in DB | Drools wins for genuinely complex, many-dimensional rule logic a non-engineer team maintains at scale; SpEL is simpler to write but is effectively allowing stored code execution from table data |
| Stacking resolution | Top-priority rule's stacking decides the whole outcome | Tiered additive by priority level | Tiered additive wins if campaigns genuinely need "sum everything above tier N, but cap it off below" layering - not a requirement surfaced by anything in this project yet |
| Priority ties | Deterministic tie-break (ruleId ASC) | Reject/throw as a config error | Throwing wins once a rule-admin UI exists that can validate and warn about ties *before* they reach production evaluation |
| Cap scope | Every action type, uniformly | RateBps only, FlatCoins uncapped | Uncapped flat bonuses win only for genuinely one-off, manually-triggered bonuses where a human already controls frequency - risky as a general default |
| Cap grant atomicity | Single CTE + `FOR UPDATE` + `RETURNING` | Read `used`, compute in Java, then conditional `UPDATE` (retry loop on conflict) | The retry-loop version is more portable across databases without CTE/locking support; on Postgres specifically, the single-statement version is strictly better (no retry logic to get wrong, one round trip) |

## Fix-up (found in S9): coins vs paise unit bug in `RateBps`
`RewardAction.RateBps.computeCoins` returned `Money.percentBps(...)` directly.
That value is a reward in **paise**, but coins are whole rupees (ADR-05:
1 coin = Rs 1 = 100 paise), so every rate rule paid 100x too many coins
(Rs 100 at 5% gave 500 coins; ADR-05 says 5). Fixed by flooring
`rewardPaise / PAISE_PER_COIN` (100) after the bps math.

**Why the S7 test missed it:** `RewardActionTest` asserted `computeCoins(10_000) == 500`,
a number copied from what the implementation produced, not derived from the
spec. The test and the bug agreed with each other. **Lesson: expected values
in tests come from the spec (ADR-05's worked example), never from running the
code under test.** The corrected test asserts 10,000 -> 5, 19,999 -> 9, 99 -> 0.
