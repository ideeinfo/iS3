package com.tongji.is3.poc.auth;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

final class PasswordHash {
    private static final String FORMAT = "pbkdf2-sha256";
    private static final int ITERATIONS = 600_000;
    private static final int SALT_BYTES = 16;
    private static final int KEY_BYTES = 32;
    private static final SecureRandom RANDOM = new SecureRandom();

    private PasswordHash() {}

    static String encode(String password) {
        byte[] salt = new byte[SALT_BYTES];
        RANDOM.nextBytes(salt);
        Base64.Encoder encoding = Base64.getUrlEncoder().withoutPadding();
        return FORMAT + "$" + ITERATIONS + "$" + encoding.encodeToString(salt) + "$"
            + encoding.encodeToString(derive(password, salt));
    }

    static boolean matches(String password, String encoded) {
        String[] parts = encoded.split("\\$", -1);
        if (parts.length != 4 || !FORMAT.equals(parts[0]) || !Integer.toString(ITERATIONS).equals(parts[1])) {
            return false;
        }
        try {
            Base64.Decoder encoding = Base64.getUrlDecoder();
            byte[] salt = encoding.decode(parts[2]);
            byte[] expected = encoding.decode(parts[3]);
            return salt.length == SALT_BYTES && expected.length == KEY_BYTES
                && MessageDigest.isEqual(derive(password, salt), expected);
        } catch (IllegalArgumentException exception) {
            return false;
        }
    }

    private static byte[] derive(String password, byte[] salt) {
        var spec = new PBEKeySpec(password.toCharArray(), salt, ITERATIONS, KEY_BYTES * Byte.SIZE);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("Password hashing is unavailable", exception);
        } finally {
            spec.clearPassword();
        }
    }
}
