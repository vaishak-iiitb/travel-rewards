# ADR-27 Flutter client: not built

**Status:** not built. The blueprint chose Riverpod (`AsyncNotifier`), go_router, Dio with interceptors (auth refresh, Idempotency-Key injection, retry), freezed and json_serializable models, and `flutter_secure_storage` for tokens. Sessions S28-S31 would build it. They were skipped in this handoff because the Flutter SDK is not installed on the build machine (docs/HANDOFF_AUDIT.md).

**What a client can use today:**
- the REST APIs (docs/api/), documented with OpenAPI at `/v3/api-docs`;
- `Idempotency-Key` on `POST /api/bookings`;
- `GET /api/bookings/{id}` for polling a saga's status and step timeline.

`scripts/demo-booking.sh` exercises the same flow a client would: earn, search, book with a retry, poll.

**If it is built:** keep the blueprint's choices. Riverpod's compile-safe providers and `AsyncValue` fit a polling status screen. Bloc is the common alternative, with more boilerplate and the same unidirectional data flow.
