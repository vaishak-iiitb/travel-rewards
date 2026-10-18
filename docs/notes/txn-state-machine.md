# Card transaction state machine and the earning handler (S9)

## What this session does
Turns card lifecycle events (`AUTHORIZED`, `CLEARED`, `REVERSED`, `REFUNDED`) into coins,
correctly under duplicates and reordering. Kafka delivery is S10; this session is the
pure domain logic plus the single-transaction handler S10 will call.

## Transition table
Rows = current state, columns = incoming event. Implemented as `TxnTransitions.decide`
(pure, no I/O) and tested cell by cell in `TxnTransitionsTest`.

| current \ event | AUTHORIZED | CLEARED | REVERSED | REFUNDED |
|---|---|---|---|---|
| (no row) | APPLIED -> AUTHORIZED | OUT_OF_ORDER | OUT_OF_ORDER | OUT_OF_ORDER |
| AUTHORIZED | DUPLICATE | APPLIED -> CLEARED | APPLIED -> REVERSED | OUT_OF_ORDER |
| CLEARED | DUPLICATE | DUPLICATE | ILLEGAL | APPLIED -> REFUNDED |
| REVERSED | DUPLICATE | ILLEGAL | DUPLICATE | ILLEGAL |
| REFUNDED | DUPLICATE | DUPLICATE | ILLEGAL | DUPLICATE |
| DECLINED | ILLEGAL | ILLEGAL | ILLEGAL | ILLEGAL |

For any non-APPLIED result, `next` equals the current state (null when there is no row).

## What each result means to the consumer (S10)
| Result | Consumer action | Why |
|---|---|---|
| APPLIED | ack | Done; state changed and side effects committed |
| DUPLICATE | ack | Already applied, or superseded. Also covers stale late arrivals (AUTHORIZED after CLEARED): nothing to learn from them |
| OUT_OF_ORDER | publish to retry topic (5s, then 1m) | The prerequisite event may still be in flight; retrying can succeed |
| ILLEGAL | publish to DLQ | No amount of waiting makes CLEARED-after-REVERSED legal; a human should look |

## Why an advisory lock, not just `SELECT ... FOR UPDATE`
`findForUpdate` locks the existing row, but the very first event for a transaction has
no row yet, and a row lock cannot lock a row that does not exist. Two threads handling
the first AUTHORIZED would both see "no row" and race to insert (one would die on the
unique constraint, which is correct but ugly). `pg_advisory_xact_lock(hashtextextended(key, 0))`
serializes every handler on the same `external_txn_id` from the first statement, whether
or not the row exists, and releases at commit/rollback. A hash collision between two
different ids only causes harmless extra waiting, never wrong results.

Lock order everywhere: **txn advisory lock -> (user/card provisioning) -> txn row -> wallet row -> lot rows.**

## Two idempotency layers, on purpose
1. **Business key**: the state machine (a second CLEARED is DUPLICATE) plus the ledger's
   `UNIQUE(source_type='EARN', source_id=externalTxnId)`. Catches the same business event
   arriving under a *new* event id (a producer that re-sends with a fresh id).
2. **Message id**: `card_transaction_events.message_id UNIQUE`. Catches an event id replayed
   against a *different* transaction (a corrupted or malicious producer). The handler then
   `setRollbackOnly()` and reports DUPLICATE, undoing even a just-inserted txn row.

**OUT_OF_ORDER events are not recorded.** If they were, their retry (same event id) would be
rejected by layer 2 as a replay and the coins would never be credited. A test proves the
same envelope is APPLIED on re-handling after AUTHORIZED arrives.

## Lazy provisioning of users and cards (simulation-only)
The spend simulator invents random user/card ids; `card_transactions` has real foreign
keys. `UserCardProvisioner` inserts placeholder `users` (`password_hash = '!PROVISIONED-NO-LOGIN'`,
email `provisioned+<uuid>@travelrewards.invalid`) and `cards` rows on first sight, with
`ON CONFLICT DO NOTHING`. It does not run for OUT_OF_ORDER/ILLEGAL/DUPLICATE results.
A real issuer feed would never reference unknown users; S12 owns real registration.

## The S7 unit-bug story
Writing the S9 tests exposed that `RateBps.computeCoins` returned paise, not coins
(Rs 100 at 5% paid 500 coins instead of 5). The S7 test had asserted 500: copied from the
implementation's output rather than derived from ADR-05. Fixed in Task 0; see the
"Fix-up" section of `rule-engine.md`. The S9 tests derive every expected number from the
seed rules by hand (see the class comment in `CardTransactionEventHandlerTest`).

## Known limitations
- **Rule windows and cap periods use processing time (`Clock`), not the event's `occurred_at`.**
  Replaying old history is judged by today's rules and today's monthly cap bucket.
- The earn amount is the amount from the AUTHORIZED event stored on the row; a CLEARED
  event carrying a different amount (real-world partial/over-clearing) is not applied.
- The row's user/card are the source of truth; a later event with a different user id is ignored.

## Design choices and trade-offs
| Decision | Chosen | Rejected | Why the alternative would win |
|---|---|---|---|
| Serializing first-event races | Transaction-scoped advisory lock on a hash of the external id | Rely on the unique constraint and retry on violation | Retry-on-violation wins when you want zero locking and failures are rare; here an explicit lock makes the outcome deterministic and testable |
| Idempotency | Business key and message id (two layers) | Message id only | Message-id-only wins for simplicity when every producer is trusted to reuse ids on retry; business key is what survives a producer that doesn't |
| Recording out-of-order events | Never | Record, tolerate re-delivery | Recording wins if you want an audit trail of every arrival; it needs a separate "seen" vs "applied" distinction |
| Out-of-order policy | Classify and let the consumer retry | Buffer events in a table and replay when the prerequisite arrives | A buffer wins with long, unbounded gaps; retry topics are simpler and S10 builds them anyway |
| Missing users/cards | Lazy placeholder provisioning | Drop the foreign keys | Dropping the FKs wins only if the schema should not model users at all; it would weaken constraints for a test tool |
| Transaction boundary | One `TransactionTemplate` in the handler; services' own templates join it | `@Transactional` | Same reasoning as S5/S6: plain objects, no proxies |
| Outbox payload | Full envelope JSON | Payload only, envelope built by the publisher | Payload-only wins if many producers share one publisher that stamps envelopes; here the event id and causation are known at write time |
