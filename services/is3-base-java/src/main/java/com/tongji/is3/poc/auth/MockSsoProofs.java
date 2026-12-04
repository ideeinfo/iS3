package com.tongji.is3.poc.auth;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.regex.Pattern;

final class MockSsoProofs {
    private static final Duration MAX_VALIDITY = Duration.ofMinutes(2);
    private static final Pattern NONCE = Pattern.compile("[A-Za-z0-9_-]{22,64}");
    private static final String ALGORITHM = "HmacSHA256";
    private final byte[] key;
    private final String username;

    MockSsoProofs(String key, String username) {
        this.key = key.getBytes(StandardCharsets.UTF_8);
        this.username = username;
        if (enabled() != !username.isBlank() || (enabled() && this.key.length < 32)) {
            throw new IllegalArgumentException("Mock SSO requires a test username and a key of at least 32 bytes");
        }
    }

    boolean enabled() {
        return key.length > 0;
    }

    String username() {
        return username;
    }

    Proof verify(String proof, Instant now) {
        if (!enabled() || proof == null || proof.length() > 160) {
            throw SessionTokens.invalidSession();
        }
        String[] parts = proof.split("\\.", -1);
        if (parts.length != 3 || !parts[0].matches("[0-9]{1,12}") || !NONCE.matcher(parts[1]).matches()) {
            throw SessionTokens.invalidSession();
        }
        Instant expiresAt = Instant.ofEpochSecond(Long.parseLong(parts[0]));
        if (!expiresAt.isAfter(now) || expiresAt.isAfter(now.plus(MAX_VALIDITY))) {
            throw SessionTokens.invalidSession();
        }
        byte[] signature;
        try {
            signature = Base64.getUrlDecoder().decode(parts[2]);
        } catch (IllegalArgumentException exception) {
            throw SessionTokens.invalidSession();
        }
        if (!MessageDigest.isEqual(sign(parts[0] + "." + parts[1]), signature)) {
            throw SessionTokens.invalidSession();
        }
        return new Proof(parts[1], expiresAt);
    }

    private byte[] sign(String payload) {
        try {
            Mac hmac = Mac.getInstance(ALGORITHM);
            hmac.init(new SecretKeySpec(key, ALGORITHM));
            return hmac.doFinal(("is3-mock-sso\n" + username + "\n" + payload).getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("Mock SSO signing is unavailable", exception);
        }
    }

    record Proof(String nonce, Instant expiresAt) {}
}
