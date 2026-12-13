package com.travelrewards.booking.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.travelrewards.commons.ratelimit.Limit;
import com.travelrewards.commons.ratelimit.RateLimitFilter;
import com.travelrewards.commons.ratelimit.RateLimitFilter.KeyBy;
import com.travelrewards.commons.ratelimit.RateLimitFilter.Rule;
import com.travelrewards.commons.ratelimit.RateLimiter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Booking's edge limits (S25, ADR-22), first match wins. All fail open: the limiter protects capacity,
 * while correctness (no double booking, no overspend) is enforced by idempotency keys and the
 * invariants, so a Redis outage must not take bookings down with it.
 */
@Configuration
@ConditionalOnProperty(name = "booking.ratelimit.enabled", havingValue = "true", matchIfMissing = true)
public class RateLimitConfig {

    @Bean
    FilterRegistrationBean<RateLimitFilter> rateLimitFilter(StringRedisTemplate redis, Clock clock, MeterRegistry meters, ObjectMapper mapper,
            @Value("${booking.ratelimit.create-booking.burst:10}") int createBurst,
            @Value("${booking.ratelimit.create-booking.per-minute:10}") int createPerMinute,
            @Value("${booking.ratelimit.search.burst:60}") int searchBurst,
            @Value("${booking.ratelimit.search.per-minute:600}") int searchPerMinute,
            @Value("${booking.ratelimit.api.burst:120}") int apiBurst,
            @Value("${booking.ratelimit.api.per-minute:1200}") int apiPerMinute) {
        RateLimitFilter filter = new RateLimitFilter(new RateLimiter(redis, clock, meters), List.of(
                new Rule("create-booking", "POST", "/api/bookings", Limit.perMinute(createBurst, createPerMinute), KeyBy.USER, true),
                new Rule("search", "GET", "/api/flights/search", Limit.perMinute(searchBurst, searchPerMinute), KeyBy.CLIENT_IP, true),
                new Rule("api", null, "/api/**", Limit.perMinute(apiBurst, apiPerMinute), KeyBy.USER, true)),
                mapper, "booking");
        FilterRegistrationBean<RateLimitFilter> reg = new FilterRegistrationBean<>(filter);
        reg.setOrder(RateLimitFilter.ORDER);
        reg.addUrlPatterns("/api/*");
        return reg;
    }
}
