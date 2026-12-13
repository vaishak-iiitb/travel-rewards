package com.travelrewards.booking.flights;

import static org.assertj.core.api.Assertions.assertThat;

import com.travelrewards.booking.flights.FlightSearchRepository.FareRow;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.random.RandomGenerator;
import org.junit.jupiter.api.Test;

/** S26: booking.search.cache-enabled=false must bypass Redis entirely (the benchmark's "no cache" arm). */
class SearchCacheSwitchTest {

    @Test
    void withTheCacheOffEverySearchGoesToTheRepositoryAndRedisIsNeverTouched() {
        AtomicInteger loads = new AtomicInteger();
        FlightSearchRepository repo = new FlightSearchRepository(null) {
            @Override
            public List<FareRow> find(String origin, String destination, Instant from, Instant to, String cabin) {
                loads.incrementAndGet();
                return List.of();
            }
        };
        // a null SearchCache: any use of the cache would throw
        FlightSearchService service = new FlightSearchService(repo, null, Clock.systemUTC(), ZoneId.of("Asia/Kolkata"),
                Duration.ofSeconds(45), Duration.ZERO, RandomGenerator.getDefault(), false);

        for (int i = 0; i < 3; i++) {
            assertThat(service.rows("DEL", "BOM", LocalDate.of(2026, 6, 20), "ECONOMY")).isEmpty();
        }
        service.evict("DEL", "BOM", LocalDate.of(2026, 6, 20), "ECONOMY");
        assertThat(loads).hasValue(3);
    }
}
