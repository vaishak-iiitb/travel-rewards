package com.travelrewards.commons.security;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import org.springframework.core.io.Resource;

/**
 * Loads RSA keys from PEM (PKCS#8 private "BEGIN PRIVATE KEY", X.509 public
 * "BEGIN PUBLIC KEY"), the format {@code scripts/gen-keys.sh} writes with
 * openssl. Keys are never committed: they live in {@code ops/keys/}
 * (gitignored) or are supplied by the environment.
 */
public final class PemKeys {

    private PemKeys() {}

    public static RSAPrivateKey privateKey(Resource resource) {
        return privateKey(read(resource));
    }

    public static RSAPublicKey publicKey(Resource resource) {
        return publicKey(read(resource));
    }

    public static RSAPrivateKey privateKey(String pem) {
        try {
            byte[] der = decode(pem, "PRIVATE KEY");
            return (RSAPrivateKey) KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Invalid RSA private key PEM", e);
        }
    }

    public static RSAPublicKey publicKey(String pem) {
        try {
            byte[] der = decode(pem, "PUBLIC KEY");
            return (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(der));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Invalid RSA public key PEM", e);
        }
    }

    /** A fresh 2048-bit RSA pair: tests and the explicit dev fallback only. */
    public static KeyPair generate() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String toPem(RSAPublicKey key) {
        return pem("PUBLIC KEY", key.getEncoded());
    }

    public static String toPem(RSAPrivateKey key) {
        return pem("PRIVATE KEY", key.getEncoded());
    }

    private static String pem(String type, byte[] der) {
        return "-----BEGIN " + type + "-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(der)
                + "\n-----END " + type + "-----\n";
    }

    private static byte[] decode(String pem, String type) {
        String begin = "-----BEGIN " + type + "-----";
        String end = "-----END " + type + "-----";
        int from = pem.indexOf(begin);
        int to = pem.indexOf(end);
        if (from < 0 || to < 0) {
            throw new IllegalStateException("Expected a PEM block of type " + type);
        }
        String body = pem.substring(from + begin.length(), to).replaceAll("\\s", "");
        return Base64.getDecoder().decode(body);
    }

    private static String read(Resource resource) {
        try (InputStream in = resource.getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.US_ASCII);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read key " + resource.getDescription()
                    + " (run `make keys` to generate local development keys)", e);
        }
    }
}
