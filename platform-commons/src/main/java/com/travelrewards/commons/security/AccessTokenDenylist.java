package com.travelrewards.commons.security;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;

/**
 * Logout for stateless tokens (ADR-21): the access token's {@code jti} is
 * stored in Redis until the token would have expired anyway, and the decoder
 * rejects listed tokens. Rewards writes the list (logout); rewards and booking
 * both read it from the same Redis, so a logged-out token is refused at both
 * (ADR-21 addendum). Keys: {@code auth:denylist:<jti>}.
 *
 * <p><b>Fail-open.</b> If Redis is unreachable, tokens are accepted (and a
 * warning is logged). The exposure is bounded by the 15-minute access TTL,
 * and refresh tokens are revoked durably in Postgres. Failing closed would
 * log every user out whenever Redis blips. Contrast: S25's fraud velocity
 * checks fail CLOSED.
 */
public class AccessTokenDenylist implements OAuth2TokenValidator<Jwt> {

    private static final Logger log = LoggerFactory.getLogger(AccessTokenDenylist.class);
    private static final String PREFIX = "auth:denylist:";

    private final StringRedisTemplate redis;
    private final Clock clock;

    public AccessTokenDenylist(StringRedisTemplate redis, Clock clock) {
        this.redis = redis;
        this.clock = clock;
    }

    public void deny(String jti, Instant expiresAt) {
        Duration ttl = Duration.between(clock.instant(), expiresAt);
        if (jti == null || ttl.isNegative() || ttl.isZero()) {
            return;
        }
        try {
            redis.opsForValue().set(PREFIX + jti, "1", ttl);
        } catch (RuntimeException e) {
            log.warn("Could not denylist token {} (Redis unavailable): it stays valid until it expires at {}", jti, expiresAt);
        }
    }

    public boolean isDenied(String jti) {
        if (jti == null) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(redis.hasKey(PREFIX + jti));
        } catch (RuntimeException e) {
            log.warn("Denylist check skipped (Redis unavailable), failing open: {}", e.toString());
            return false;
        }
    }

    @Override
    public OAuth2TokenValidatorResult validate(Jwt token) {
        return isDenied(token.getId()) ? JwtSupport.failure("Token has been revoked") : OAuth2TokenValidatorResult.success();
    }
}
