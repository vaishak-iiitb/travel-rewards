# ADR-11 Event format: JSON with a versioned envelope and JSON Schema

**Decision:** Every event is JSON in an `EventEnvelope<T>` (events-contract) with these fields:
- `event_id` (UUIDv7) and `event_type`;
- `event_version`, `occurred_at`;
- `aggregate_type`, `aggregate_id`;
- `correlation_id`, `causation_id`;
- `producer`, `payload`.

Field names are snake_case (`EventJsonMapper`). Payload schemas are JSON Schema files under `events-contract/src/main/resources/schemas`, and the rewards consumer validates every incoming card event with `EventSchemaValidator`. Compatibility rules (docs/event-contracts.md):
- only add optional fields;
- never rename or remove a field;
- bump `event_version` and dual-publish for a breaking change.

Consumers ignore unknown fields (`FAIL_ON_UNKNOWN_PROPERTIES=false`).

**Chosen over:**
- Avro with a Schema Registry: compact, with enforced compatibility, but one more container and toolchain.
- Protobuf: compact and typed, but code generation.

**When the alternative wins:** high volume, where payload size and parse cost matter. Many teams and languages, where a registry's enforced compatibility checks are worth the infrastructure.

**Known gap:** the simulator (the producer) does not validate against the schemas; only the consumer does.

See docs/notes/event-design.md.
