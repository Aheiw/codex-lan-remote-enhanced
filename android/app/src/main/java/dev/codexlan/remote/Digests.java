package dev.codexlan.remote;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

final class Digests {
    static String sha256(String text) {
        try {
            return hex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    static String hex(byte[] bytes) {
        char[] result = new char[bytes.length * 2];
        int i = 0;
        for (byte b : bytes) {
            result[i++] = Character.forDigit((b & 255) >>> 4, 16);
            result[i++] = Character.forDigit(b & 15, 16);
        }
        return new String(result);
    }
}
