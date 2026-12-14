package com.travelrewards.rewards.auth;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Auth settings (ADR-21).
 *
 * @param issuer        {@code iss} of user access tokens
 * @param audience      {@code aud} of user access tokens
 * @param accessTtl     access-token lifetime (short: revocation is otherwise hard)
 * @param refreshTtl    refresh-token lifetime
 * @param keysDir       directory with user-jwt-private.pem, user-jwt-public.pem, service-jwt-public.pem (make keys)
 * @param devGenerateKeys generate ephemeral in-memory keys when files are missing. Tests and throwaway
 *                      dev runs only: tokens die on restart, and other services cannot validate them
 * @param serviceIssuer the only {@code iss} accepted on /internal/** (booking-service)
 * @param serviceAudience {@code aud} that service tokens must carry
 * @param bcryptStrength BCrypt cost (ADR-21: at least 10)
 */
@ConfigurationProperties("auth")
public record AuthProperties(
        @DefaultValue("travel-rewards") String issuer,
        @DefaultValue("travel-rewards-api") String audience,
        @DefaultValue("15m") Duration accessTtl,
        @DefaultValue("30d") Duration refreshTtl,
        @DefaultValue("ops/keys") String keysDir,
        @DefaultValue("false") boolean devGenerateKeys,
        @DefaultValue("booking-service") String serviceIssuer,
        @DefaultValue("rewards-service") String serviceAudience,
        @DefaultValue("12") int bcryptStrength) {
}
