package com.travelrewards.booking.auth;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * How booking-service validates user access tokens. rewards-service issues them (RS256); booking
 * only needs the PUBLIC key, {@code user-jwt-public.pem} in {@code keysDir}.
 *
 * @param keysDir         directory holding user-jwt-public.pem (make keys writes ops/keys)
 * @param devGenerateKeys tests only: no key file -> an ephemeral pair (tokens from a real rewards won't validate)
 * @param issuer          expected {@code iss}, same as rewards' auth.issuer
 * @param audience        expected {@code aud}, same as rewards' auth.audience
 */
@ConfigurationProperties("auth")
public record AuthProperties(
        @DefaultValue("ops/keys") String keysDir,
        @DefaultValue("false") boolean devGenerateKeys,
        @DefaultValue("travel-rewards") String issuer,
        @DefaultValue("travel-rewards-api") String audience) {}
