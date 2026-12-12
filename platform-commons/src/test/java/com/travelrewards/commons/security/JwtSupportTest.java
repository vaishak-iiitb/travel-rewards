package com.travelrewards.commons.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.security.KeyPair;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwtValidationException;
import org.springframework.security.oauth2.jwt.BadJwtException;

class JwtSupportTest {

    static final Instant NOW = Instant.parse("2026-06-15T10:00:00Z");
    static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    static final KeyPair KEYS = PemKeys.generate();
    static final JwtEncoder ENCODER = JwtSupport.encoder((RSAPublicKey) KEYS.getPublic(), (RSAPrivateKey) KEYS.getPrivate(), "k1");
    static final JwtDecoder DECODER = JwtSupport.decoder((RSAPublicKey) KEYS.getPublic(), CLOCK, "issuer-a", "aud-a");

    @Test
    void aValidTokenDecodes() {
        Jwt jwt = DECODER.decode(token(ENCODER, "issuer-a", "aud-a", NOW.plusSeconds(60)));
        assertThat(jwt.getSubject()).isEqualTo("user-1");
    }

    @Test
    void expiredWrongIssuerAndWrongAudienceAreRejected() {
        assertThatThrownBy(() -> DECODER.decode(token(ENCODER, "issuer-a", "aud-a", NOW.minusSeconds(1))))
                .isInstanceOf(JwtValidationException.class);
        assertThatThrownBy(() -> DECODER.decode(token(ENCODER, "issuer-b", "aud-a", NOW.plusSeconds(60))))
                .isInstanceOf(JwtValidationException.class);
        assertThatThrownBy(() -> DECODER.decode(token(ENCODER, "issuer-a", "aud-b", NOW.plusSeconds(60))))
                .isInstanceOf(JwtValidationException.class);
    }

    @Test
    void aTokenSignedByAnotherKeyIsRejected() {
        KeyPair other = PemKeys.generate();
        JwtEncoder forger = JwtSupport.encoder((RSAPublicKey) other.getPublic(), (RSAPrivateKey) other.getPrivate(), "k1");
        assertThatThrownBy(() -> DECODER.decode(token(forger, "issuer-a", "aud-a", NOW.plusSeconds(60))))
                .isInstanceOf(BadJwtException.class);
    }

    @Test
    void aTamperedPayloadIsRejected() {
        String[] parts = token(ENCODER, "issuer-a", "aud-a", NOW.plusSeconds(60)).split("\\.");
        String forgedPayload = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"sub\":\"admin\",\"iss\":\"issuer-a\",\"aud\":[\"aud-a\"],\"exp\":9999999999}".getBytes());
        assertThatThrownBy(() -> DECODER.decode(parts[0] + "." + forgedPayload + "." + parts[2]))
                .isInstanceOf(BadJwtException.class);
    }

    @Test
    void anUnsignedAlgNoneTokenIsRejected() {
        String header = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("{\"alg\":\"none\"}".getBytes());
        String body = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"sub\":\"admin\",\"iss\":\"issuer-a\",\"aud\":[\"aud-a\"],\"exp\":9999999999}".getBytes());
        assertThatThrownBy(() -> DECODER.decode(header + "." + body + ".")).isInstanceOf(BadJwtException.class);
    }

    @Test
    void pemRoundTrips() {
        RSAPublicKey pub = PemKeys.publicKey(new ByteArrayResource(PemKeys.toPem((RSAPublicKey) KEYS.getPublic()).getBytes()));
        RSAPrivateKey priv = PemKeys.privateKey(new ByteArrayResource(PemKeys.toPem((RSAPrivateKey) KEYS.getPrivate()).getBytes()));
        assertThat(pub).isEqualTo(KEYS.getPublic());
        assertThat(priv.getModulus()).isEqualTo(((RSAPrivateKey) KEYS.getPrivate()).getModulus());
    }

    @Test
    void serviceTokensCarryScopeAndAreCachedUntilNearExpiry() {
        MutableTestClock clock = new MutableTestClock(NOW);
        ServiceTokenIssuer issuer = new ServiceTokenIssuer(ENCODER, clock, "booking-service", "rewards-service",
                List.of("rewards:reserve"), Duration.ofMinutes(4));
        JwtDecoder serviceDecoder = JwtSupport.decoder((RSAPublicKey) KEYS.getPublic(), clock, "booking-service", "rewards-service");

        String first = issuer.token();
        Jwt jwt = serviceDecoder.decode(first);
        assertThat(jwt.getClaimAsString("scope")).isEqualTo("rewards:reserve");
        assertThat(jwt.getSubject()).isEqualTo("booking-service");

        clock.now = NOW.plus(Duration.ofMinutes(2));
        assertThat(issuer.token()).isSameAs(first);
        clock.now = NOW.plus(Duration.ofMinutes(3).plusSeconds(1)); // < 1/4 of lifetime left
        assertThat(issuer.token()).isNotEqualTo(first);
    }

    static String token(JwtEncoder encoder, String issuer, String audience, Instant exp) {
        JwtClaimsSet claims = JwtClaimsSet.builder().issuer(issuer).subject("user-1").audience(List.of(audience))
                .issuedAt(exp.minusSeconds(900)).expiresAt(exp).build();
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(SignatureAlgorithm.RS256).build(), claims)).getTokenValue();
    }

    static final class MutableTestClock extends Clock {
        volatile Instant now;
        MutableTestClock(Instant now) { this.now = now; }
        @Override public Instant instant() { return now; }
        @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
    }
}
