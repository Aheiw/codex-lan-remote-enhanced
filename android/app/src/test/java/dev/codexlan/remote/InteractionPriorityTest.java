package dev.codexlan.remote;

import org.junit.Test;

import static org.junit.Assert.*;

public class InteractionPriorityTest {
    private static final long MS = 1_000_000L;

    private static final class Fixture {
        long now, delay;
        int reads;
        final InteractionPriority.Scheduler scheduler = new InteractionPriority.Scheduler(
            () -> { reads++; return now; }, nanos -> {
                assertEquals("one wait per block", 0, delay);
                assertTrue(nanos > 0 && nanos <= 10 * MS);
                delay = nanos;
            });

        long checkAt(long ms) {
            now = ms * MS;
            delay = 0;
            scheduler.yieldTransfer();
            return delay;
        }
    }

    @Test public void backgroundWorkDoesNotReadTheClockOrDelayBlocks() {
        Fixture f = new Fixture();
        assertEquals(0, f.checkAt(0));
        for (String op : new String[]{null, "", "model", "state", "upload", "approve-other"}) {
            f.scheduler.signal(op);
            try (var ignored = f.scheduler.begin(op)) {
                assertEquals(0, f.checkAt(1));
            }
        }
        assertEquals(0, f.reads);
    }

    @Test public void chatApprovalAndStopYieldOnlyWhileSending() {
        for (String op : new String[]{"start", "steer", "continue", "history-edit", "queue", "queue-edit",
                                      "queue-resume", "queue-send-now", "approve", "answer", "interrupt"}) {
            Fixture f = new Fixture();
            f.scheduler.signal(op);
            assertEquals(op, 0, f.checkAt(0));
            try (var ignored = f.scheduler.begin(op)) {
                assertEquals(op, 0, f.checkAt(2));
                assertEquals(op, 0, f.checkAt(31));
                assertEquals(op, 10 * MS, f.checkAt(32));
                assertEquals(op, 8 * MS, f.checkAt(34));
            }
            assertEquals(op, 0, f.checkAt(35));
        }
    }

    @Test public void abandonedHintAndStalledPostExpireWithoutTimers() {
        Fixture f = new Fixture();
        f.scheduler.signal("start");
        assertEquals(10 * MS, f.checkAt(32));
        assertEquals(0, f.checkAt(64));
        int reads = f.reads;
        assertEquals(0, f.checkAt(100));
        assertEquals(reads, f.reads);
        var old = f.scheduler.begin("approve");
        assertEquals(10 * MS, f.checkAt(100 + 352));
        assertEquals(0, f.checkAt(100 + 384));
        try (var next = f.scheduler.begin("interrupt")) {
            old.close();
            assertEquals(9 * MS, f.checkAt(100 + 385));
        }
    }

    @Test public void closingAnOverlappingRequestCannotDropAnotherOneOrAQueuedHint() {
        Fixture f = new Fixture();
        var first = f.scheduler.begin("start");
        f.now = 2 * MS;
        var second = f.scheduler.begin("approve");
        second.close();
        second.close();
        assertEquals(0, f.checkAt(3));
        f.scheduler.signal("interrupt");
        first.close();
        assertEquals(6 * MS, f.checkAt(36));
        assertEquals(3 * MS, f.checkAt(64)); // The last gap must end at the hint's own deadline.
        assertEquals(0, f.checkAt(67));
    }

    @Test public void finishingAfterAnOlderPostExpiredPreservesTheFileSlot() {
        Fixture f = new Fixture();
        var older = f.scheduler.begin("start");
        f.now = 100 * MS;
        var newer = f.scheduler.begin("approve");
        assertEquals(8 * MS, f.checkAt(450));
        newer.close();
        f.now = 461 * MS;
        try (var ignored = f.scheduler.begin("interrupt")) {
            older.close();
            assertEquals(0, f.checkAt(461));
            assertEquals(10 * MS, f.checkAt(480));
        }
    }

    @Test public void aLateResponseCannotMoveTheDeadlineOfAnAlreadyIdleScheduler() {
        Fixture f = new Fixture();
        var stalled = f.scheduler.begin("start");
        f.now = 1000 * MS;
        stalled.close();
        f.scheduler.signal("interrupt");
        assertEquals(0, f.checkAt(1000));
        assertEquals(10 * MS, f.checkAt(1032));
    }

    @Test public void continuousCommandsCannotRestartGapsOrStarveTransfers() {
        Fixture f = new Fixture();
        for (int ms = 0; ms < 96; ms++) {
            f.now = ms * MS;
            f.scheduler.signal("start");
            try (var ignored = f.scheduler.begin("interrupt")) {
                long expected = ms < 32 ? 0 : Math.max(0, 10 - ms % 32) * MS;
                assertEquals(expected, f.checkAt(ms));
                assertEquals(expected, f.checkAt(ms)); // Another worker shares the same gap.
            }
        }
        f.now = 150 * MS;
        f.scheduler.signal("approve");
        assertEquals(0, f.checkAt(150));
        assertEquals(10 * MS, f.checkAt(182));
    }

    @Test public void interruptionIsNeverConsumedOrTurnedIntoARetry() {
        Fixture f = new Fixture();
        f.scheduler.signal("approve");
        try {
            Thread.currentThread().interrupt();
            assertEquals(0, f.checkAt(0));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        var scheduler = new InteractionPriority.Scheduler(() -> f.now, nanos -> Thread.currentThread().interrupt());
        try (var ignored = scheduler.begin("interrupt")) {
            f.now = 32 * MS;
            scheduler.yieldTransfer();
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test public void onlyIntermediateProgressIsCoalescedDuringInteraction() {
        Fixture f = new Fixture();
        assertFalse(f.scheduler.progressDue(299, false));
        assertTrue(f.scheduler.progressDue(300, false));
        f.scheduler.signal("queue");
        assertFalse(f.scheduler.progressDue(300, false));
        assertTrue(f.scheduler.progressDue(600, false));
        assertTrue(f.scheduler.progressDue(0, true));
        f.now = 64 * MS;
        assertTrue(f.scheduler.progressDue(300, false));
    }
}
