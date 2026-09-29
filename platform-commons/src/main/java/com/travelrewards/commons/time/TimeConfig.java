package com.travelrewards.commons.time;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Publishes a single {@link Clock} bean ({@link Clock#systemUTC()}) for the
 * whole application to inject. Domain code must never call
 * {@code Instant.now()} or {@code LocalDate.now()} directly - always take a
 * {@link Clock} in the constructor. This is what lets tests control "now" to
 * exercise coin expiry, hold TTLs, reward caps, etc. deterministically instead
 * of sleeping or racing the wall clock. See ADR-30.
 */
@Configuration
public class TimeConfig {

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }
}
