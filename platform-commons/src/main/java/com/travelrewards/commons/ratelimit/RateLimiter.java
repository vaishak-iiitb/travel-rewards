package com.travelrewards.commons.ratelimit;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scripting.support.ResourceScriptSource;

/**
 * Distributed token bucket in Redis (ADR-22): one Lua script per check, so read-refill-take is atomic
 * across every instance of the service. Time comes from the injected Clock (deterministic tests); a
 * skewed instance can only under-refill, never mint tokens (the script ignores time going backwards).
 *
 * <p>When Redis fails, the {@code failOpen} policy decides: allow (availability first: the limiter
 * protects capacity, it is not a correctness control) or deny (for endpoints where abuse costs more
 * than an outage, e.g. login brute force). Either way the decision is marked {@code degraded} and
 * counted as {@code ratelimit.decisions{result=error}}.
 */
public class RateLimiter {

    private static final Logger log = LoggerFactory.getLogger(RateLimiter.class);

    public record Decision(boolean allowed, Duration retryAfter, long remaining, boolean degraded) {}

    private final StringRedisTemplate redis;
    private final Clock clock;
    private final MeterRegistry meters;
    private final DefaultRedisScript<List> script;

    public RateLimiter(StringRedisTemplate redis, Clock clock, MeterRegistry meters) {
        this.redis = redis;
        this.clock = clock;
        this.meters = meters;
        this.script = new DefaultRedisScript<>();
        this.script.setScriptSource(new ResourceScriptSource(new ClassPathResource("ratelimit/token_bucket.lua")));
        this.script.setResultType(List.class);
    }

    /** Takes one token from bucket {@code key}. {@code rule} only labels the metric. */
    public Decision tryAcquire(String rule, String key, Limit limit, boolean failOpen) {
        try {
            List<?> r = redis.execute(script, List.of(key), Integer.toString(limit.capacity()),
                    Double.toString(limit.refillPerSecond()), Long.toString(clock.millis()), "1");
            boolean allowed = ((Number) r.get(0)).longValue() == 1;
            Decision d = new Decision(allowed, Duration.ofMillis(((Number) r.get(1)).longValue()), ((Number) r.get(2)).longValue(), false);
            meters.counter("ratelimit.decisions", "rule", rule, "result", allowed ? "allowed" : "limited").increment();
            return d;
        } catch (RuntimeException e) {
            meters.counter("ratelimit.decisions", "rule", rule, "result", "error").increment();
            log.warn("rate limiter unavailable ({}); failing {} for rule {}", e.toString(), failOpen ? "open" : "closed", rule);
            return new Decision(failOpen, Duration.ofSeconds(1), -1, true);
        }
    }
}
