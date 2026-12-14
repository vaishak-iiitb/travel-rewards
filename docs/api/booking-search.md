# Flight search API (booking-service)

`GET /api/flights/search` is public, needs no token, and runs on `http://localhost:8082`. Flights and fares are **simulated**: fictional "TR" flight numbers on domestic Indian routes, seeded for the next 90 days.

| Parameter | Required | Rule |
|---|---|---|
| `origin`, `destination` | yes | IATA-style 3 uppercase letters, and different from each other |
| `date` | yes | `YYYY-MM-DD`, the local departure date (IST). Today up to 365 days ahead. |
| `cabin` | no | `ECONOMY` (default), `PREMIUM_ECONOMY` or `BUSINESS`. Case-insensitive. |
| `passengers` | no | 1-9 (default 1). Only fares with at least this many seats are listed. |
| `sort` | no | `price` (default: the lowest fare, then departure), `departure` or `duration` |
| `page`, `size` | no | page 0-100 (default 0), size 1-50 (default 20) |

```json
{"items":[{"flight_instance_id":"…","flight_no":"TR101","origin":"DEL","destination":"BOM",
  "departure_at":"2026-12-16T00:30:00Z","arrival_at":"2026-12-16T02:40:00Z","duration_min":130,
  "cabin":"ECONOMY","lowest_price_paise":455000,
  "fares":[{"fare_bucket_id":"…","fare_class":"Q","price_paise":455000,"seats_available":30,"total_paise":910000}, …]}],
 "page":0,"size":20,"total_results":3}
```

- `total_paise` is the price per passenger multiplied by `passengers`.
- Flights that have already departed are left out, and so are flights with no fare that can seat the party.
- `seats_available` **may be up to about 60 s stale**, because results are cached. Booking re-checks availability atomically when it places the hold.

Errors are 422 problem+json with one of these codes:
- `SAME_ORIGIN_AND_DESTINATION`
- `INVALID_CABIN`
- `INVALID_SORT`
- `DATE_OUT_OF_RANGE`
- `VALIDATION_FAILED`, with a `fields` map, for a bad airport code or passenger count.

Page-based paging is used here, not cursors, because one route has only a handful of flights a day and they all come from one cached entry. See `docs/notes/search-and-caching.md`.
