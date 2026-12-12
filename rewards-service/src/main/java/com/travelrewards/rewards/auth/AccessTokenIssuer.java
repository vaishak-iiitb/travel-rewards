package com.travelrewards.rewards.auth;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;

/**
 * Mints user access tokens: RS256, {@code sub} = user id, {@code scope=user},
 * a unique {@code jti} (the handle for the logout denylist), and a short
 * {@code exp}. No PII (no email) in the token: it is only base64, not encrypted.
 */
public class AccessTokenIssuer {

    public record IssuedToken(String value, String jti, Instant expiresAt) {}

    private final JwtEncoder encoder;
    private final Clock clock;
    private final AuthProperties props;

    public AccessTokenIssuer(JwtEncoder encoder, Clock clock, AuthProperties props) {
        this.encoder = encoder;
        this.clock = clock;
        this.props = props;
    }

    public IssuedToken issue(UUID userId) {
        Instant now = clock.instant();
        Instant exp = now.plus(props.accessTtl());
        String jti = UUID.randomUUID().toString();
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(props.issuer()).subject(userId.toString()).audience(List.of(props.audience()))
                .issuedAt(now).notBefore(now).expiresAt(exp).id(jti)
                .claim("scope", "user")
                .build();
        String token = encoder.encode(JwtEncoderParameters.from(JwsHeader.with(SignatureAlgorithm.RS256).keyId("user-1").build(), claims))
                .getTokenValue();
        return new IssuedToken(token, jti, exp);
    }
}
