package dev.codexlan.remote;

import static org.junit.Assert.*;
import org.junit.Test;

public class RichTextHintsTest {
    private final RichTextHints cache = new RichTextHints();
    private final String plain = "a".repeat(512);
    private final String rich = plain.substring(1) + "*";

    @Test public void exactBodyIsRequiredEvenWhenKeyAndLengthMatch() {
        var original = cache.lookup("pc", "chat:t:r", plain);
        assertNull(original.heightHash);
        assertSame(original, cache.lookup("pc", "chat:t:r", new String(plain.toCharArray())));
        var edited = cache.lookup("pc", "chat:t:r", rich);
        assertNotSame(original, edited);
        assertEquals(MessageBody.fnv1a64Hex(rich), edited.heightHash);
        String formula = plain.substring(1) + "$";
        assertEquals(MessageBody.fnv1a64Hex(formula), cache.lookup("pc", "chat:t:r", formula).heightHash);
        assertNull(cache.lookup("pc", "chat:t:r", plain).heightHash);
    }

    @Test public void returningToRecentChatReusesOnlyItsOwnMetadata() {
        var a = cache.lookup("pc", "a:t:r", rich);
        var b = cache.lookup("pc", "b:t:r", rich);
        assertNotSame(a, b);
        assertSame(a, cache.lookup("pc", "a:t:r", rich));
        assertNotSame(a, cache.lookup("other", "a:t:r", rich));
        assertNotSame(a, cache.lookup("pc", "a:t:r", rich));
        assertNotSame(b, cache.lookup("pc", "b:t:r", rich));
    }

    @Test public void collisionsWeakCollectionAndExplicitClearAreMisses() {
        assertEquals("Aa".hashCode(), "BB".hashCode());
        var a = cache.lookup("pc", "Aa", rich);
        assertNotSame(a, cache.lookup("pc", "BB", rich));
        var again = cache.lookup("pc", "Aa", rich);
        assertNotSame(a, again);
        again.clear();
        var rebuilt = cache.lookup("pc", "Aa", rich);
        assertNotSame(again, rebuilt);
        assertEquals(a.heightHash, rebuilt.heightHash);
        cache.clear();
        assertNotSame(rebuilt, cache.lookup("pc", "Aa", rich));
    }

    @Test public void missingIdentityShortBodiesAndOversizedKeysAreNotCached() {
        assertNull(cache.lookup("", "row", plain));
        assertNull(cache.lookup("pc", "", plain));
        assertNull(cache.lookup("pc", "row", plain.substring(1)));
        assertNull(cache.lookup("pc", "k".repeat(257), plain));
        assertNotNull(cache.lookup("pc", "k".repeat(256), plain));
    }

    @Test public void moreThanThirtyTwoKeysNeverDisplaceTheCurrentBodyWithAnotherResult() {
        var original = new RichTextHints.Hint[128];
        for (int i = 0; i < original.length; i++) {
            original[i] = cache.lookup("pc", "row:" + i, i % 2 == 0 ? plain : rich);
        }
        int hits = 0;
        for (int i = original.length - 1; i >= 0; i--) {
            var next = cache.lookup("pc", "row:" + i, i % 2 == 0 ? plain : rich);
            if (next == original[i]) hits++;
            assertEquals(i % 2 == 0 ? null : MessageBody.fnv1a64Hex(rich), next.heightHash);
        }
        assertTrue(hits > 0 && hits <= 32);
    }
}
