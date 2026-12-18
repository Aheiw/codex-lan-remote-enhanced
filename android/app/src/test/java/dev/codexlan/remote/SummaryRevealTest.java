package dev.codexlan.remote;

import org.junit.Test;
import static org.junit.Assert.*;

public class SummaryRevealTest {
    @Test public void longPauseDoesNotDrainTheSummaryInOneTick() {
        String text = "x".repeat(1200);
        int afterNormalTick = SummaryReveal.advance(text, 17, 80, 600);
        assertEquals(65, afterNormalTick);
        assertEquals(afterNormalTick, SummaryReveal.advance(text, 17, 60_000, 600));
        assertEquals(afterNormalTick, SummaryReveal.advance(text, 17, Long.MAX_VALUE, 600));
    }

    @Test public void everyTickAfterAPauseKeepsMakingBoundedProgress() {
        String text = "x".repeat(1200);
        int visible = 0;
        for (long elapsed : new long[]{60_000, 48, 48, 60_000, 48}) {
            int next = SummaryReveal.advance(text, visible, elapsed, 600);
            assertTrue(next > visible);
            assertTrue(next - visible <= 48);
            assertTrue(next < text.length());
            visible = next;
        }
    }

    @Test public void revealNeverSplitsASurrogatePair() {
        String text = "A\uD83D\uDE00B";
        assertEquals(3, SummaryReveal.boundary(text, 2));
        assertEquals(3, SummaryReveal.advance(text, 1, 48, 20));
        assertEquals(text.length(), SummaryReveal.advance(text, 3, 48, 600));
    }

    @Test public void longPauseStillStopsAtAWholeCodePoint() {
        String text = "A" + "\uD83D\uDE00".repeat(200);
        int visible = SummaryReveal.advance(text, 1, 60_000, 600);
        assertEquals(49, visible);
        assertFalse(Character.isHighSurrogate(text.charAt(visible - 1)));
        assertFalse(Character.isLowSurrogate(text.charAt(visible)));
        assertTrue(visible < text.length());
    }

    @Test public void emptyAndFinishedSummariesStayFinished() {
        assertEquals(0, SummaryReveal.advance(null, 0, 60_000, 600));
        assertEquals(0, SummaryReveal.advance("", 0, 60_000, 600));
        assertEquals(3, SummaryReveal.advance("end", 3, 60_000, 600));
    }
}
