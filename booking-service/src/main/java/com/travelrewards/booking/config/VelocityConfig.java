package com.travelrewards.booking.config;

import com.travelrewards.booking.bookings.VelocityRules;
import com.travelrewards.commons.ratelimit.SlidingWindowLimiter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Clock;
import java.time.Duration;

/** Velocity rules on new bookings (S27). On by default; off in the test yml, like the rate limits. */
@Configuration
@ConditionalOnProperty(name = "booking.velocity.enabled", havingValue = "true", matchIfMissing = true)
public class VelocityConfig {

    @Bean
    VelocityRules velocityRules(StringRedisTemplate redis, Clock clock, MeterRegistry meters,
            @Value("${booking.velocity.max-distinct-cards:3}") int maxDistinctCards,
            @Value("${booking.velocity.max-cash-paise:50000000}") long maxCashPaise,
            @Value("${booking.velocity.window:24h}") Duration window) {
        return new VelocityRules(new SlidingWindowLimiter(redis, clock, meters),
                new VelocityRules.Settings(maxDistinctCards, maxCashPaise, window));
    }
}
