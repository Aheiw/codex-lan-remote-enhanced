package dev.codexlan.remote;

import java.util.Objects;

/** Tracks encrypted preference revisions without retaining decrypted credentials. */
final class EncryptedValueSnapshot {
    private static final Value UNLOADED = new Value(false, null, null);
    private volatile Value value = UNLOADED;

    void remember(String ciphertext, String iv) {
        value = new Value(true, ciphertext, iv);
    }

    boolean matches(String ciphertext, String iv) {
        Value current = value;
        return current.loaded
            && Objects.equals(current.ciphertext, ciphertext)
            && Objects.equals(current.iv, iv);
    }

    private static final class Value {
        final boolean loaded;
        final String ciphertext;
        final String iv;

        Value(boolean loaded, String ciphertext, String iv) {
            this.loaded = loaded;
            this.ciphertext = ciphertext;
            this.iv = iv;
        }
    }
}
