package com.travelrewards.rewards.config;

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
 * Rewards' edge limits (S25, ADR-22), first match wins. Login and registration are keyed by client IP
 * and fail CLOSED: password guessing is exactly what a limiter is for, so with Redis down they answer
 * 503 rather than allow unlimited attempts (every other endpoint keeps working). The rest of /api is
 * per user and fails open. /internal (service-to-service, the saga) is not limited: booking's bulkhead
 * and the saga's backoff already bound it, and throttling it would only stretch sagas.
 */
@Configuration
@ConditionalOnProperty(name = "rewards.ratelimit.enabled", havingValue = "true", matchIfMissing = true)
public class RateLimitConfig {

    @Bean
    FilterRegistrationBean<RateLimitFilter> rateLimitFilter(StringRedisTemplate redis, Clock clock, MeterRegistry meters, ObjectMapper mapper,
            @Value("${rewards.ratelimit.login.burst:10}") int loginBurst,
            @Value("${rewards.ratelimit.login.per-minute:10}") int loginPerMinute,
            @Value("${rewards.ratelimit.register.burst:5}") int registerBurst,
            @Value("${rewards.ratelimit.register.per-minute:5}") int registerPerMinute,
            @Value("${rewards.ratelimit.api.burst:120}") int apiBurst,
            @Value("${rewards.ratelimit.api.per-minute:1200}") int apiPerMinute) {
        RateLimitFilter filter = new RateLimitFilter(new RateLimiter(redis, clock, meters), List.of(
                new Rule("login", "POST", "/api/auth/login", Limit.perMinute(loginBurst, loginPerMinute), KeyBy.CLIENT_IP, false),
                new Rule("register", "POST", "/api/auth/register", Limit.perMinute(registerBurst, registerPerMinute), KeyBy.CLIENT_IP, false),
                new Rule("api", null, "/api/**", Limit.perMinute(apiBurst, apiPerMinute), KeyBy.USER, true)),
                mapper, "rewards");
        FilterRegistrationBean<RateLimitFilter> reg = new FilterRegistrationBean<>(filter);
        reg.setOrder(RateLimitFilter.ORDER);
        reg.addUrlPatterns("/api/*");
        return reg;
    }
}
