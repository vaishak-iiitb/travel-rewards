# Event design and the schema-validation trade-off (S8)

## JSON over Avro/Protobuf
ADR-11's call: JSON with an explicit envelope, not Avro/Protobuf with a
schema registry. JSON is human-readable directly in kafka-ui (useful while
building and demoing this project), needs zero extra infrastructure, and
round-trips through plain Jackson - the same library every other JSON
boundary in this project already uses. The cost: no compile-time
cross-language enforcement, and larger payloads than a binary format - both
acceptable for a project of this size with one producer language (Java)
throughout.

## Why no schema-validation library was added
Every dependency added in this project so far has been either pinned by
Spring Boot's own managed BOM (Jackson, Testcontainers modules, HikariCP -
a version I never had to choose myself) or, where a new unmanaged
dependency genuinely couldn't be avoided, one with an extremely
well-established, stable Maven coordinate. A JSON-Schema validation library
is a new, unmanaged dependency whose exact `groupId:artifactId:version`
would have to be hand-picked without a way to confirm it actually resolves
against Maven Central from this environment - a real risk of handing over
code that doesn't compile.

The chosen alternative: commit real `.schema.json` files as the canonical,
human-and-tooling-readable documentation of the wire format, and write
`EventSchemaValidator` as a small hand-rolled validator enforcing the exact
same required-field and type rules those files describe, using nothing but
`Jackson`'s `JsonNode`, which is already a proven dependency. This is more
code to maintain than "add one library and point it at a file," and is
explicitly a narrower validator than a real JSON-Schema engine (no
`$ref`, no `oneOf`, no format beyond what's hand-coded) - a reasonable
trade for removing an unverifiable dependency from a project meant to be
buildable and runnable the first time, every time.

If/when this project adds a real schema-validation library, the `.schema.json`
files are already there to point it at - no wire-format change required,
only a swap of *how* the same rules get checked.

## Design choices and trade-offs
| Decision | Chosen | Rejected | Why the alternative would win |
|---|---|---|---|
| Event format | JSON + explicit envelope | Avro/Protobuf + schema registry | Avro/Protobuf wins at higher scale or with multiple producer languages, where compact wire format and enforced compatibility rules start to matter more than human-readability |
| Schema enforcement mechanism | Hand-rolled validator + committed schema docs | A JSON-Schema validation library (e.g. networknt, everit) | The library wins decisively once someone can verify its coordinates locally and add it themselves - this is a "not verifiable from here" constraint, not a judgment that hand-rolling is generally better |
| Payload shape | One shared payload for all 4 lifecycle event types | Four distinct payload schemas, one per event type | Four distinct schemas would win if the stages genuinely carried different fields (they don't yet - all four describe the same underlying transaction at a different moment) |
