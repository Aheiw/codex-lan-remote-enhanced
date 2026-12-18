package dev.codexlan.remote;

import org.junit.Test;

import static org.junit.Assert.*;

public class EncryptedValueSnapshotTest {
    @Test public void unloadedSnapshotNeverMatches() {
        assertFalse(new EncryptedValueSnapshot().matches(null, null));
    }

    @Test public void matchingEncryptedValueCanSkipDecryption() {
        EncryptedValueSnapshot snapshot = new EncryptedValueSnapshot();
        snapshot.remember("ciphertext", "iv");

        assertTrue(snapshot.matches("ciphertext", "iv"));
    }

    @Test public void changesToEitherEncryptedFieldInvalidateSnapshot() {
        EncryptedValueSnapshot snapshot = new EncryptedValueSnapshot();
        snapshot.remember("ciphertext", "iv");

        assertFalse(snapshot.matches("new ciphertext", "iv"));
        assertFalse(snapshot.matches("ciphertext", "new iv"));
    }
}
