package dev.senz.waiting;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

final class SmpPassword {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();

    static String generate() {
        return ENCODER.encodeToString(random(12));
    }

    static String hash(String code) {
        byte[] salt = random(16);
        return ENCODER.encodeToString(salt) + "." + ENCODER.encodeToString(derive(code, salt));
    }

    static boolean validHash(String hash) {
        return hash.matches("[A-Za-z0-9_-]{22}\\.[A-Za-z0-9_-]{43}");
    }

    static boolean matches(String code, String hash) {
        if (code == null || code.length() > 64 || !validHash(hash)) return false;
        String[] parts = hash.split("\\.", 2);
        return MessageDigest.isEqual(DECODER.decode(parts[1]), derive(code, DECODER.decode(parts[0])));
    }

    private static byte[] random(int length) {
        byte[] result = new byte[length];
        RANDOM.nextBytes(result);
        return result;
    }

    private static byte[] derive(String code, byte[] salt) {
        char[] chars = code.toCharArray();
        var spec = new PBEKeySpec(chars, salt, 210_000, 256);
        Arrays.fill(chars, '\0');
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("Password hashing unavailable", error);
        } finally {
            spec.clearPassword();
        }
    }

    private SmpPassword() {}
}
