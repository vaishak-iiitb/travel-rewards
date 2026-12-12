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
 * The service-token key pair: booking signs its calls to rewards' /internal/** with the private
 * half (rewards holds only the public half). Files from `make keys`; never committed.
 */
public record ServiceTokenKeys(RSAPublicKey publicKey, RSAPrivateKey privateKey) {

    private static final Logger log = LoggerFactory.getLogger(ServiceTokenKeys.class);

    public static ServiceTokenKeys load(AuthProperties props) {
        Path dir = Path.of(props.keysDir());
        Path priv = dir.resolve("service-jwt-private.pem");
        Path pub = dir.resolve("service-jwt-public.pem");
        if (Files.isReadable(priv) && Files.isReadable(pub)) {
            return new ServiceTokenKeys(PemKeys.publicKey(new FileSystemResource(pub)), PemKeys.privateKey(new FileSystemResource(priv)));
        }
        if (!props.devGenerateKeys()) {
            throw new IllegalStateException("Service JWT keys not found in '" + dir.toAbsolutePath()
                    + "'. Run `make keys` (or set AUTH_KEYS_DIR).");
        }
        log.warn("auth.dev-generate-keys=true and no service key files in {}: EPHEMERAL service key pair; "
                + "rewards-service will reject these tokens", dir.toAbsolutePath());
        KeyPair pair = PemKeys.generate();
        return new ServiceTokenKeys((RSAPublicKey) pair.getPublic(), (RSAPrivateKey) pair.getPrivate());
    }
}
