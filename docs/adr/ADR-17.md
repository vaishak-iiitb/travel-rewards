# ADR-17 Inventory model

**Decision:** Seats are counted per fare bucket: `fare_buckets(flight_instance_id, cabin, fare_class)` with `seats_total` and `seats_available`. There is no row per seat. A hold decrements the counter with one conditional statement: `UPDATE ... SET seats_available = seats_available - :n WHERE id = :id AND seats_available >= :n RETURNING ...`. `CHECK (seats_available >= 0)` is the last line of defense.

**Implementation notes (S15):**
- The seeder gives every flight five buckets: ECONOMY Q/M/Y (30/40/50 seats; 1.0x/1.4x/2.0x the base fare), PREMIUM_ECONOMY W (18 seats, 2.5x) and BUSINESS J (12 seats, 5x). The base fare is Rs 35 per scheduled minute, rounded to Rs 10.
- All of this is simulated. These are not real airline fares.
- The seeder is idempotent through `UNIQUE(flight_instance_id, cabin, fare_class)`. A rerun never resets `seats_available` on a bucket that already has holds.

**Chosen over:** one row per seat (it enables seat maps, but multi-seat holds must lock N rows in order) and Redis counters (fast, but which store is the truth becomes ambiguous).

**When the alternative wins:** when seat selection is a product requirement, you need seat rows (or a seat map beside the counters).
