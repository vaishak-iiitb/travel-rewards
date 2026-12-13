package com.travelrewards.rewards.auth;

import com.travelrewards.commons.security.AccessTokenDenylist;
import com.travelrewards.commons.error.ConflictException;
import com.travelrewards.commons.error.UnauthorizedException;
import com.travelrewards.commons.id.Ids;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Register, login, refresh (rotation with reuse detection) and logout (ADR-21).
 *
 * <p><b>Refresh rotation.</b> Every refresh consumes the presented token
 * (ACTIVE -> ROTATED) and issues a new one in the same family, under a row
 * lock. Presenting a token that was already rotated means two parties hold
 * it: the legitimate client and a thief, and we cannot tell which is which.
 * So the whole family is revoked (both are logged out) and the call fails.
 * The revocation is committed even though the request fails. A client that
 * races itself with two refreshes of the same token loses its session the
 * same way: the accepted cost of strict reuse detection.
 *
 * <p><b>No user enumeration on login.</b> An unknown email still runs a BCrypt
 * comparison (against a dummy hash), so the response time and the error
 * ({@code INVALID_CREDENTIALS}) are the same as for a wrong password.
 * Registration does reveal that an email is taken (409). Avoiding that would
 * need an email-verification flow, which is out of scope.
 */
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    public record TokenPair(String accessToken, long expiresInSeconds, String refreshToken, UUID userId) {}

    private enum RefreshOutcome { OK, UNKNOWN, EXPIRED, REUSED }

    private final UserRepository users;
    private final RefreshTokenRepository refreshTokens;
    private final AccessTokenIssuer accessTokens;
    private final AccessTokenDenylist denylist;
    private final PasswordEncoder passwords;
    private final Clock clock;
    private final AuthProperties props;
    private final TransactionTemplate tx;
    private final String dummyHash;

    public AuthService(UserRepository users, RefreshTokenRepository refreshTokens, AccessTokenIssuer accessTokens,
                       AccessTokenDenylist denylist, PasswordEncoder passwords, Clock clock, AuthProperties props,
                       DataSource dataSource) {
        this.users = users;
        this.refreshTokens = refreshTokens;
        this.accessTokens = accessTokens;
        this.denylist = denylist;
        this.passwords = passwords;
        this.clock = clock;
        this.props = props;
        this.tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        this.dummyHash = passwords.encode("dummy-password-for-timing-equalisation");
    }

    public UUID register(String email, String password) {
        UUID id = Ids.newId(clock);
        if (!users.insert(id, normalise(email), passwords.encode(password))) {
            throw new ConflictException("EMAIL_TAKEN", "An account with this email already exists");
        }
        return id;
    }

    public TokenPair login(String email, String password) {
        Optional<UserRepository.UserRow> user = users.findByEmail(normalise(email));
        boolean matches = passwords.matches(password, user.map(UserRepository.UserRow::passwordHash).orElse(dummyHash));
        if (user.isEmpty() || !matches || !"ACTIVE".equals(user.get().status())) {
            throw new UnauthorizedException("INVALID_CREDENTIALS", "Invalid email or password");
        }
        UUID userId = user.get().id();
        return tx.execute(s -> issuePair(userId, Ids.newId(clock)));
    }

    public TokenPair refresh(String refreshToken) {
        String hash = sha256(refreshToken);
        Object[] result = new Object[1];
        RefreshOutcome outcome = tx.execute(s -> {
            Optional<RefreshTokenRepository.RefreshRow> row = refreshTokens.lockByHash(hash);
            if (row.isEmpty()) {
                return RefreshOutcome.UNKNOWN;
            }
            RefreshTokenRepository.RefreshRow r = row.get();
            if (!"ACTIVE".equals(r.status())) {
                int revoked = refreshTokens.revokeFamily(r.familyId());
                log.warn("Refresh token reuse detected for user {} (family {}): revoked {} token(s)", r.userId(), r.familyId(), revoked);
                return RefreshOutcome.REUSED;
            }
            if (!r.expiresAt().isAfter(clock.instant())) {
                return RefreshOutcome.EXPIRED;
            }
            refreshTokens.markRotated(r.id(), clock.instant());
            result[0] = issuePair(r.userId(), r.familyId());
            return RefreshOutcome.OK;
        });
        if (outcome != RefreshOutcome.OK) {
            throw new UnauthorizedException("INVALID_REFRESH_TOKEN", "Refresh token is invalid, expired or revoked");
        }
        return (TokenPair) result[0];
    }

    /** Revokes the refresh token's family (if it belongs to this user) and denylists the current access token. */
    public void logout(UUID userId, String refreshToken, String accessJti, Instant accessExpiresAt) {
        if (refreshToken != null && !refreshToken.isBlank()) {
            tx.executeWithoutResult(s -> refreshTokens.lockByHash(sha256(refreshToken))
                    .filter(r -> r.userId().equals(userId))
                    .ifPresent(r -> refreshTokens.revokeFamily(r.familyId())));
        }
        denylist.deny(accessJti, accessExpiresAt);
    }

    private TokenPair issuePair(UUID userId, UUID familyId) {
        AccessTokenIssuer.IssuedToken access = accessTokens.issue(userId);
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String refresh = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        Instant now = clock.instant();
        refreshTokens.insert(Ids.newId(clock), familyId, userId, sha256(refresh), now, now.plus(props.refreshTtl()));
        return new TokenPair(access.value(), props.accessTtl().toSeconds(), refresh, userId);
    }

    static String normalise(String email) {
        return email == null ? null : email.trim().toLowerCase(Locale.ROOT);
    }

    static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
