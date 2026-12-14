package com.travelrewards.booking.flights;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.ZoneId;
import java.util.HashSet;
import java.util.Set;
import java.util.random.RandomGenerator;
import org.junit.jupiter.api.Test;

class TtlJitterTest {

    @Test
    void ttlsSpreadAcrossTheJitterWindowAndStayInsideIt() {
        FlightSearchService service = new FlightSearchService(null, null, Clock.systemUTC(), ZoneId.of("Asia/Kolkata"),
                Duration.ofSeconds(45), Duration.ofSeconds(15), RandomGenerator.of("L64X128MixRandom"));
        Set<Long> seconds = new HashSet<>();
        for (int i = 0; i < 2_000; i++) {
            Duration ttl = service.ttlWithJitter();
            assertThat(ttl).isBetween(Duration.ofSeconds(30), Duration.ofSeconds(60));
            seconds.add(ttl.toSeconds());
        }
        assertThat(seconds).as("spread, not one expiry instant").hasSizeGreaterThan(20);
    }

    @Test
    void zeroJitterIsExactlyTheTtl() {
        FlightSearchService service = new FlightSearchService(null, null, Clock.systemUTC(), ZoneId.of("Asia/Kolkata"),
                Duration.ofSeconds(45), Duration.ZERO, RandomGenerator.getDefault());
        assertThat(service.ttlWithJitter()).isEqualTo(Duration.ofSeconds(45));
    }

    @Test
    void baseFaresAreRoundedToTenRupees() {
        assertThat(FareTemplate.baseFarePaise(130)).isEqualTo(455_000);
        assertThat(FareTemplate.baseFarePaise(61)).isEqualTo(214_000); // 213,500 -> 214,000
    }
}
