package com.travelrewards.booking.auth;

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
 * The user-token public key. Booking never holds the user private key; in dev-generate mode (tests)
 * an ephemeral pair is made and the private half is kept only so tests can mint tokens.
 */
public record UserTokenKeys(RSAPublicKey publicKey, RSAPrivateKey privateKeyForTestsOnly) {

    private static final Logger log = LoggerFactory.getLogger(UserTokenKeys.class);

    public static UserTokenKeys load(AuthProperties props) {
        Path pub = Path.of(props.keysDir()).resolve("user-jwt-public.pem");
        if (Files.isReadable(pub)) {
            return new UserTokenKeys(PemKeys.publicKey(new FileSystemResource(pub)), null);
        }
        if (!props.devGenerateKeys()) {
            throw new IllegalStateException("User JWT public key not found at '" + pub.toAbsolutePath()
                    + "'. Run `make keys` (or set AUTH_KEYS_DIR).");
        }
        log.warn("auth.dev-generate-keys=true and no {}: using an EPHEMERAL key pair; "
                + "tokens issued by rewards-service will not validate", pub.toAbsolutePath());
        KeyPair pair = PemKeys.generate();
        return new UserTokenKeys((RSAPublicKey) pair.getPublic(), (RSAPrivateKey) pair.getPrivate());
    }
}
