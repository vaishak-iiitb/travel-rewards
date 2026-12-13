package com.travelrewards.commons.ratelimit;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Applies the first matching {@link Rule} to each request (S25). Runs after Spring Security, so a
 * per-user rule keys on the authenticated subject and an unauthenticated request to a protected path
 * has already been rejected (401) without spending anyone's tokens. Limited requests get 429
 * problem+json {@code RATE_LIMITED} with {@code Retry-After} (whole seconds, rounded up); if the
 * limiter is down and the rule fails closed, 503 {@code RATE_LIMITER_UNAVAILABLE}.
 *
 * <p>Not a {@code @Component}: each service builds it with its own rules (payment has no Redis).
 */
public class RateLimitFilter extends OncePerRequestFilter {

    /** Right after UserIdMdcFilter (-99), which runs right after Spring Security (-100). */
    public static final int ORDER = -98;

    public enum KeyBy { USER, CLIENT_IP }

    /** {@code method} null = any method; {@code pathPattern} in Ant style, e.g. {@code /api/bookings/**}. */
    public record Rule(String name, String method, String pathPattern, Limit limit, KeyBy keyBy, boolean failOpen) {}

    private static final AntPathMatcher PATHS = new AntPathMatcher();

    private final RateLimiter limiter;
    private final List<Rule> rules;
    private final ObjectMapper mapper;
    private final String keyPrefix;

    public RateLimitFilter(RateLimiter limiter, List<Rule> rules, ObjectMapper mapper, String service) {
        this.limiter = limiter;
        this.rules = List.copyOf(rules);
        this.mapper = mapper;
        this.keyPrefix = "rl:" + service + ":";
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Rule rule = match(request);
        if (rule == null) {
            chain.doFilter(request, response);
            return;
        }
        String subject = subject(request, rule.keyBy());
        RateLimiter.Decision d = limiter.tryAcquire(rule.name(), keyPrefix + rule.name() + ":" + subject, rule.limit(), rule.failOpen());
        if (d.remaining() >= 0) {
            response.setHeader("X-RateLimit-Remaining", Long.toString(d.remaining()));
        }
        if (d.allowed()) {
            chain.doFilter(request, response);
            return;
        }
        long retrySeconds = Math.max(1, (d.retryAfter().toMillis() + 999) / 1000);
        response.setHeader("Retry-After", Long.toString(retrySeconds));
        if (d.degraded()) {
            write(response, 503, "Service Unavailable", "Rate limiting is unavailable and this endpoint fails closed; retry shortly",
                    "RATE_LIMITER_UNAVAILABLE");
        } else {
            write(response, 429, "Too Many Requests", "Rate limit for " + rule.name() + " exceeded; retry after " + retrySeconds + " s",
                    "RATE_LIMITED");
        }
    }

    private Rule match(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        for (Rule r : rules) {
            if ((r.method() == null || r.method().equalsIgnoreCase(request.getMethod())) && PATHS.match(r.pathPattern(), path)) {
                return r;
            }
        }
        return null;
    }

    private static String subject(HttpServletRequest request, KeyBy keyBy) {
        if (keyBy == KeyBy.USER) {
            Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            if (auth != null && auth.isAuthenticated() && !(auth instanceof AnonymousAuthenticationToken)) {
                return "u:" + auth.getName();
            }
        }
        // The socket peer. Behind the Nginx edge (ops/nginx) set server.forward-headers-strategy=native so that
        // this is the client, taken from X-Forwarded-For only as written by the trusted proxy.
        return "ip:" + request.getRemoteAddr();
    }

    private void write(HttpServletResponse response, int status, String title, String detail, String code) throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", "about:blank");
        body.put("title", title);
        body.put("status", status);
        body.put("detail", detail);
        body.put("error_code", code);
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        mapper.writeValue(response.getOutputStream(), body);
    }
}
