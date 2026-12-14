package com.travelrewards.commons.security;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;

/**
 * Mints short-lived service-to-service tokens (ADR-21), for example booking
 * calling rewards: {@code sub=iss=booking-service}, {@code aud=rewards-service},
 * {@code scope=rewards:reserve}. The token is cached and re-minted when less
 * than a quarter of its lifetime remains. Production would use mTLS or a
 * workload identity instead. This is the honest simulation of that idea.
 */
public class ServiceTokenIssuer {

    private final JwtEncoder encoder;
    private final Clock clock;
    private final String serviceName;
    private final String audience;
    private final List<String> scopes;
    private final Duration ttl;
    private volatile String cached;
    private volatile Instant cachedExpiry = Instant.EPOCH;

    public ServiceTokenIssuer(JwtEncoder encoder, Clock clock, String serviceName, String audience,
                              List<String> scopes, Duration ttl) {
        this.encoder = encoder;
        this.clock = clock;
        this.serviceName = serviceName;
        this.audience = audience;
        this.scopes = List.copyOf(scopes);
        this.ttl = ttl;
    }

    public synchronized String token() {
        Instant now = clock.instant();
        if (cached != null && now.isBefore(cachedExpiry.minus(ttl.dividedBy(4)))) {
            return cached;
        }
        Instant exp = now.plus(ttl);
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(serviceName).subject(serviceName).audience(List.of(audience))
                .issuedAt(now).expiresAt(exp).id(UUID.randomUUID().toString())
                .claim("scope", String.join(" ", scopes))
                .build();
        cached = encoder.encode(JwtEncoderParameters.from(JwsHeader.with(SignatureAlgorithm.RS256).build(), claims))
                .getTokenValue();
        cachedExpiry = exp;
        return cached;
    }
}
