package com.travelrewards.rewards.auth;

import com.travelrewards.commons.security.PemKeys;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.FileSystemResource;

/**
 * The RSA keys rewards-service needs: the user-token pair (it is the issuer)
 * and the service-token PUBLIC key (booking signs, rewards verifies). In
 * dev-generate mode the service private key is also kept, only so tests can
 * mint service tokens.
 */
public record JwtKeys(RSAPublicKey userPublic, RSAPrivateKey userPrivate, RSAPublicKey servicePublic,
                      RSAPrivateKey servicePrivateForTestsOnly) {

    private static final Logger log = LoggerFactory.getLogger(JwtKeys.class);

    public static JwtKeys load(AuthProperties props) {
        Path dir = Path.of(props.keysDir());
        Path userPriv = dir.resolve("user-jwt-private.pem");
        Path userPub = dir.resolve("user-jwt-public.pem");
        Path servicePub = dir.resolve("service-jwt-public.pem");
        if (Files.isReadable(userPriv) && Files.isReadable(userPub) && Files.isReadable(servicePub)) {
            return new JwtKeys(PemKeys.publicKey(new FileSystemResource(userPub)),
                    PemKeys.privateKey(new FileSystemResource(userPriv)),
                    PemKeys.publicKey(new FileSystemResource(servicePub)), null);
        }
        if (!props.devGenerateKeys()) {
            throw new IllegalStateException("JWT keys not found in '" + dir.toAbsolutePath()
                    + "'. Run `make keys` (or set AUTH_KEYS_DIR).");
        }
        log.warn("auth.dev-generate-keys=true and no key files in {}: using EPHEMERAL keys "
                + "(tokens die on restart; other services cannot validate them)", dir.toAbsolutePath());
        KeyPair user = PemKeys.generate();
        KeyPair service = PemKeys.generate();
        return new JwtKeys((RSAPublicKey) user.getPublic(), (RSAPrivateKey) user.getPrivate(),
                (RSAPublicKey) service.getPublic(), (RSAPrivateKey) service.getPrivate());
    }
}
