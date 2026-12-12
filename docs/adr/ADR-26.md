# ADR-26 Search and caching

**Decision:** Search is a plain indexed SQL query: `idx_flights_search (origin, destination, departure_at)`, joined to fare buckets through their unique key. Results are cached in Redis, cache-aside, with key `search:v1:{origin}:{destination}:{date}:{cabin}`. The TTL is 45 s plus or minus 15 s of uniform jitter. A per-key single-flight in each JVM guards against stampedes. Invalidation is TTL-only.

**Implementation notes (S15):**
- The passenger count, "not departed yet", sorting and paging are applied after the cache, so one cached entry serves every passenger count.
- The cache fails open: if Redis errors, a read is a miss and a write is skipped. Redis health is excluded from the service's health check.
- The stance: **search is eventually consistent, booking is strongly consistent.** A search can show seats that are up to one TTL out of date. The hold's conditional decrement is the authority.

**Chosen over:**
- Elasticsearch: overkill for one indexed equality-plus-range query.
- No cache: fine at this load, but the cache shows where one belongs.
- Event-driven invalidation on every hold: precise, but every hold would then write to Redis. Seat counts change constantly, so most invalidations would be wasted.

**When the alternative wins:** a search engine wins for fuzzy or multi-city search and faceting. Write-through or event invalidation wins when stale data is unacceptable, which here it is not, because the hold re-checks availability.
