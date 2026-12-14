# Event contracts (S8)

## Envelope
Every event this project publishes is wrapped in the envelope from ADR-11:

```json
{
  "event_id": "018f...",
  "event_type": "card.transaction.cleared",
  "event_version": 1,
  "occurred_at": "2026-10-03T10:15:30.123Z",
  "aggregate_type": "card_transaction",
  "aggregate_id": "txn_9f3a...",
  "correlation_id": null,
  "causation_id": null,
  "producer": "spend-simulator",
  "payload": { }
}
```

`correlation_id`/`causation_id` are omitted (not emitted as `null`) when absent - see `EventJsonMapper`.

## Compatibility rules
1. Add fields only. Never rename or remove an existing field.
2. Consumers must ignore fields they don't recognize (`FAIL_ON_UNKNOWN_PROPERTIES=false` in `EventJsonMapper` - every consumer built on this module gets this for free).
3. A breaking change bumps `event_version` and the producer dual-publishes both versions during migration.

## Event types (`card.transaction.*`)
| Type | Meaning |
|---|---|
| `card.transaction.authorized` | Card authorization placed a hold |
| `card.transaction.cleared` | Authorization settled - this is what earns coins (FR-R2) |
| `card.transaction.reversed` | Authorization reversed before clearing (never settled) |
| `card.transaction.refunded` | A previously cleared transaction was refunded - triggers clawback |

All four share one payload shape (`CardTransactionPayload`) - the lifecycle stage lives in the envelope's `event_type`, not in four different payload schemas.

## Schema files
`events-contract/src/main/resources/schemas/envelope.schema.json` and
`card-transaction-payload.schema.json` are draft-07 JSON Schema documents -
committed as the canonical reference for the wire format. They are **not**
mechanically loaded by a schema-validation library in this codebase; see
`docs/notes/event-design.md` for why, and `EventSchemaValidator` for the
hand-rolled equivalent that *is* exercised by tests.

## Topics (ADR-12)
| Topic | Key | Partitions |
|---|---|---|
| `card.transactions.v1` | `card_id` | 6 |
| `card.transactions.retry.5s` | `card_id` | 6 |
| `card.transactions.retry.1m` | `card_id` | 6 |
| `card.transactions.dlq` | `card_id` | 1 |

Created idempotently by `KafkaTopics.ensureExist` at spend-simulator startup, and by rewards-service's `NewTopic` beans (S10). The names live in `events-contract` as `CardTransactionTopics`.

### Retry and DLQ headers (S10)
Records on the retry topics and the DLQ carry the original key and value unchanged, plus these UTF-8 string headers (`RetryHeaders`):

| Header | On | Meaning |
|---|---|---|
| `x-original-topic`, `x-original-partition`, `x-original-offset` | retry, DLQ | Where the record first arrived. Replay sends it back to `x-original-topic` |
| `x-attempts` | retry, DLQ | Retry-topic hops so far |
| `x-not-before` | retry | Epoch millis. The retry listener pauses the partition until then |
| `x-error-reason` | retry, DLQ | `OUT_OF_ORDER`, `TRANSIENT`, `ILLEGAL_TRANSITION` or `POISON` |
| `x-error-message`, `x-failed-at` | retry, DLQ | Human-readable cause (truncated to 1,000 chars) and time |
| `x-stacktrace` | DLQ | First 4,000 chars of the stack trace, when there was an exception |
| `x-replayed` | main | Set by `make replay-dlq`: `<dlq partition>@<dlq offset>` |

## Running the simulator
```bash
make up   # Kafka must be running
mvn -q -DskipTests package       # or: make build
java -jar spend-simulator/target/spend-simulator-0.1.0-SNAPSHOT.jar \
  --bootstrap-servers=localhost:9092 --users=50 --count=500 \
  --refund-pct=0.05 --duplicate-pct=0.02 --out-of-order-pct=0.03 --seed=42
```
Open http://localhost:8090 (kafka-ui) to see the messages on `card.transactions.v1`.


## Rewards events (S9) - topic `rewards.events.v1`
Published by rewards-service through its outbox and the S11 polling publisher (at-least-once, so consumers must dedupe by `event_id`, also sent as the Kafka header `event-id`). Kafka key = `user_id`
(envelope `aggregate_id`), producer `rewards-service`, `correlation_id` = external transaction id,
`causation_id` = the card event that triggered it.

| event_type | Payload (snake_case on the wire) |
|---|---|
| `rewards.coins.credited` | `user_id`, `external_txn_id`, `coins`, `expires_at`, `contributions[{rule_id, rule_version, coins}]` (contributions sum to `coins`) |
| `rewards.coins.clawed_back` | `user_id`, `external_txn_id`, `requested_coins`, `clawed_back_coins`, `shortfall_coins` |
| `rewards.coins.expired` (S11) | `user_id`, `coins`, `lots`, `expired_at`. No correlation or causation id: it is produced by the expiry job |
