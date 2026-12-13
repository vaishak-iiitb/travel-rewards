package com.travelrewards.booking.flights;

import com.travelrewards.booking.cache.SingleFlight;
import com.travelrewards.booking.flights.FlightSearchRepository.FareRow;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.random.RandomGenerator;

/**
 * Flight search: cache-aside over one indexed query per (route, day, cabin). The cache holds every
 * bucket for that key; passenger count, "not departed yet", sorting and paging are applied after
 * the cache, so one cached entry serves every passenger count.
 *
 * <p>Search is eventually consistent: seats shown can be up to one TTL old. The hold (S16) is the
 * authority and re-checks availability atomically.
 */
public class FlightSearchService {

    public enum Sort { PRICE, DEPARTURE, DURATION }

    public record Query(String origin, String destination, LocalDate date, String cabin, int passengers,
                        Sort sort, int page, int size) {}

    public record FareOption(UUID fareBucketId, String fareClass, long pricePaise, int seatsAvailable, long totalPaise) {}

    public record FlightOffer(UUID flightInstanceId, String flightNo, String origin, String destination,
                              Instant departureAt, Instant arrivalAt, long durationMin, String cabin,
                              long lowestPricePaise, List<FareOption> fares) {}

    public record Results(List<FlightOffer> items, int page, int size, int totalResults) {}

    private final FlightSearchRepository repository;
    private final SearchCache cache;
    private final SingleFlight<List<FareRow>> singleFlight = new SingleFlight<>();
    private final Clock clock;
    private final ZoneId zone;
    private final Duration ttl;
    private final Duration jitter;
    private final RandomGenerator random;
    private final boolean cacheEnabled;

    public FlightSearchService(FlightSearchRepository repository, SearchCache cache, Clock clock, ZoneId zone,
                               Duration ttl, Duration jitter, RandomGenerator random) {
        this(repository, cache, clock, zone, ttl, jitter, random, true);
    }

    /**
     * {@code cacheEnabled=false} (property booking.search.cache-enabled) sends every search straight to
     * Postgres, with no Redis and no single flight. It exists for the S26 with/without-cache benchmark.
     */
    public FlightSearchService(FlightSearchRepository repository, SearchCache cache, Clock clock, ZoneId zone,
                               Duration ttl, Duration jitter, RandomGenerator random, boolean cacheEnabled) {
        this.cacheEnabled = cacheEnabled;
        this.repository = repository;
        this.cache = cache;
        this.clock = clock;
        this.zone = zone;
        this.ttl = ttl;
        this.jitter = jitter;
        this.random = random;
    }

    public Results search(Query q) {
        List<FareRow> rows = rows(q.origin(), q.destination(), q.date(), q.cabin());
        Instant now = clock.instant();
        Map<UUID, List<FareRow>> byFlight = new LinkedHashMap<>();
        for (FareRow r : rows) {
            if (r.departureAt().isAfter(now) && r.seatsAvailable() >= q.passengers()) {
                byFlight.computeIfAbsent(r.flightInstanceId(), k -> new ArrayList<>()).add(r);
            }
        }
        List<FlightOffer> offers = new ArrayList<>();
        for (List<FareRow> fares : byFlight.values()) {
            FareRow first = fares.getFirst();
            List<FareOption> options = fares.stream()
                    .sorted(Comparator.comparingLong(FareRow::pricePaise))
                    .map(f -> new FareOption(f.fareBucketId(), f.fareClass(), f.pricePaise(), f.seatsAvailable(),
                            f.pricePaise() * q.passengers()))
                    .toList();
            offers.add(new FlightOffer(first.flightInstanceId(), first.flightNo(), first.origin(), first.destination(),
                    first.departureAt(), first.arrivalAt(), Duration.between(first.departureAt(), first.arrivalAt()).toMinutes(),
                    q.cabin(), options.getFirst().pricePaise(), options));
        }
        offers.sort(switch (q.sort()) {
            case PRICE -> Comparator.comparingLong(FlightOffer::lowestPricePaise).thenComparing(FlightOffer::departureAt);
            case DEPARTURE -> Comparator.comparing(FlightOffer::departureAt);
            case DURATION -> Comparator.comparingLong(FlightOffer::durationMin).thenComparing(FlightOffer::departureAt);
        });
        int from = Math.min(q.page() * q.size(), offers.size());
        int to = Math.min(from + q.size(), offers.size());
        return new Results(List.copyOf(offers.subList(from, to)), q.page(), q.size(), offers.size());
    }

    /** Cache-aside with a per-key single flight on a miss. */
    List<FareRow> rows(String origin, String destination, LocalDate date, String cabin) {
        if (!cacheEnabled) {
            return load(origin, destination, date, cabin);
        }
        String key = key(origin, destination, date, cabin);
        return cache.get(key).orElseGet(() -> singleFlight.run(key, () -> {
            // A caller that missed just after another's load finished loads again: rare, harmless.
            List<FareRow> loaded = load(origin, destination, date, cabin);
            cache.put(key, loaded, ttlWithJitter());
            return loaded;
        }));
    }

    private List<FareRow> load(String origin, String destination, LocalDate date, String cabin) {
        Instant dayStart = date.atStartOfDay(zone).toInstant();
        return repository.find(origin, destination, dayStart, date.plusDays(1).atStartOfDay(zone).toInstant(), cabin);
    }

    public void evict(String origin, String destination, LocalDate date, String cabin) {
        if (!cacheEnabled) {
            return;
        }
        cache.evict(key(origin, destination, date, cabin));
    }

    static String key(String origin, String destination, LocalDate date, String cabin) {
        return "search:v1:" + origin + ":" + destination + ":" + date + ":" + cabin;
    }

    /** ttl +/- jitter, uniformly: entries written together do not all expire in the same instant. */
    Duration ttlWithJitter() {
        long j = jitter.toMillis();
        long offset = j == 0 ? 0 : random.nextLong(-j, j + 1);
        return ttl.plusMillis(offset);
    }

    public LocalDate today() {
        return LocalDate.now(clock.withZone(zone));
    }
}
