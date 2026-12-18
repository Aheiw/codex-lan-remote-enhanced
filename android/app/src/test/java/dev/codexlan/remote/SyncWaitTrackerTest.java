package dev.codexlan.remote;

import org.junit.Test;
import static org.junit.Assert.*;

public class SyncWaitTrackerTest {
    @Test public void sameChatWaitAccumulatesUntilReady() {
        SyncWaitTracker tracker = new SyncWaitTracker();
        tracker.waiting("chat-a", 4, 0);
        tracker.waiting("chat-a", 4, 1200);

        assertEquals(2500, tracker.ready("chat-a", 4, 2500));
        assertEquals(-1, tracker.ready("chat-a", 4, 3000));
    }

    @Test public void switchingChatOrSyncEpochCannotReuseAnOldWait() {
        SyncWaitTracker tracker = new SyncWaitTracker();
        tracker.waiting("chat-a", 4, 100);

        assertEquals(-1, tracker.ready("chat-b", 4, 9000));
        tracker.waiting("chat-b", 4, 10000);
        assertEquals(700, tracker.ready("chat-b", 4, 10700));

        tracker.waiting("chat-b", 5, 20000);
        assertEquals(300, tracker.ready("chat-b", 5, 20300));
    }

    @Test public void offlineResetStartsANewWaitAfterReconnect() {
        SyncWaitTracker tracker = new SyncWaitTracker();
        tracker.waiting("chat-a", 4, 100);
        tracker.reset();
        tracker.waiting("chat-a", 4, 50000);

        assertEquals(900, tracker.ready("chat-a", 4, 50900));
    }

    @Test public void staleReadyDoesNotClearNewerChatWait() {
        SyncWaitTracker tracker = new SyncWaitTracker();
        tracker.waiting("chat-a", 4, 100);
        tracker.waiting("chat-b", 5, 1000);

        assertEquals(-1, tracker.ready("chat-a", 4, 5000));
        assertEquals(700, tracker.ready("chat-b", 5, 1700));
    }
}
