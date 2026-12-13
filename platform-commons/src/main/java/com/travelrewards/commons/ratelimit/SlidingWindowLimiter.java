package com.travelrewards.commons.ratelimit;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scripting.support.ResourceScriptSource;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * Weighted sliding-window log in Redis (S27, ADR-22 addendum): "at most {@code limit} total weight of
 * distinct members in the last {@code window}". With weight 1 it counts distinct things (cards per
 * user); with an amount as the weight it caps a rolling sum (cash per user per day). The token bucket
 * ({@link RateLimiter}) cannot do either: it counts requests, not distinct members or money, and a
 * retried request would spend a second token where this records its member once.
 *
 * <p>One Lua script per call, so prune-sum-check-add is atomic across instances. Time comes from the
 * injected Clock. Memory is one ZSET entry and one HASH field per member in the window, so this is for
 * low-volume velocity rules, not for request rate limiting. When Redis fails, {@code failOpen} decides
 * and the decision is marked {@code degraded} ({@code velocity.decisions{result=error}}).
 */
public class SlidingWindowLimiter {

    private static final Logger log = LoggerFactory.getLogger(SlidingWindowLimiter.class);

    /**
     * @param retryAfter when the member would fit; empty when allowed, or when it can never fit
     *                   ({@code neverFits}: its weight alone exceeds the limit)
     * @param used       weight in the window after this call (-1 when degraded)
     */
    public record Decision(boolean allowed, Optional<Duration> retryAfter, boolean neverFits, long used, boolean degraded) {}

    private final StringRedisTemplate redis;
    private final Clock clock;
    private final MeterRegistry meters;
    private final DefaultRedisScript<List> script;

    public SlidingWindowLimiter(StringRedisTemplate redis, Clock clock, MeterRegistry meters) {
        this.redis = redis;
        this.clock = clock;
        this.meters = meters;
        this.script = new DefaultRedisScript<>();
        this.script.setScriptSource(new ResourceScriptSource(new ClassPathResource("ratelimit/sliding_window.lua")));
        this.script.setResultType(List.class);
    }

    /**
     * Records {@code member} with {@code weight} in window {@code key} if the total stays within
     * {@code limit}. A member already in the window is allowed again without adding weight.
     * {@code rule} only labels the metric.
     */
    public Decision tryRecord(String rule, String key, String member, long weight, long limit, Duration window, boolean failOpen) {
        if (weight <= 0 || limit <= 0 || member == null || member.isBlank() || window.isNegative() || window.isZero()) {
            throw new IllegalArgumentException("weight and limit must be > 0, member non-blank, window positive");
        }
        String tagged = "{" + key + "}";
        try {
            List<?> r = redis.execute(script, List.of(tagged + ":z", tagged + ":w"), Long.toString(window.toMillis()),
                    Long.toString(limit), Long.toString(clock.millis()), member, Long.toString(weight));
            boolean allowed = ((Number) r.get(0)).longValue() == 1;
            long retryMs = ((Number) r.get(1)).longValue();
            long used = ((Number) r.get(2)).longValue();
            meters.counter("velocity.decisions", "rule", rule, "result", allowed ? "allowed" : "limited").increment();
            return new Decision(allowed, allowed || retryMs < 0 ? Optional.empty() : Optional.of(Duration.ofMillis(retryMs)),
                    !allowed && retryMs < 0, used, false);
        } catch (RuntimeException e) {
            meters.counter("velocity.decisions", "rule", rule, "result", "error").increment();
            log.warn("velocity limiter unavailable ({}); failing {} for rule {}", e.toString(), failOpen ? "open" : "closed", rule);
            return new Decision(failOpen, Optional.empty(), false, -1, true);
        }
    }
}
