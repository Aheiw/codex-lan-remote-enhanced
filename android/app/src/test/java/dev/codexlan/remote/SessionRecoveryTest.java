package dev.codexlan.remote;

import java.util.List;
import org.junit.Test;
import static dev.codexlan.remote.SessionRecovery.FOREGROUND;
import static dev.codexlan.remote.SessionRecovery.IGNORE;
import static dev.codexlan.remote.SessionRecovery.wakeDelay;
import static org.junit.Assert.*;

public class SessionRecoveryTest {
    @Test public void foregroundKeepsAnIdleStreamThroughItsNextHeartbeat() {
        long frame = 1000;
        long returned = frame + 9000;
        long check = returned + wakeDelay(true, returned, frame, FOREGROUND);
        assertEquals(frame + 12000, check);
        assertTrue(wakeDelay(true, check, frame + 10000, FOREGROUND) > 0);
        assertEquals(0, wakeDelay(true, check, frame, FOREGROUND));
    }

    @Test public void longSleepNeedsNoExtraGraceButRecentBackgroundProgressCounts() {
        long unlocked = 3600000;
        assertEquals(0, wakeDelay(true, unlocked, 5000, FOREGROUND));
        assertEquals(7000, wakeDelay(true, unlocked, unlocked - 5000, FOREGROUND));
        assertEquals(1, wakeDelay(true, unlocked, unlocked - 11999, FOREGROUND));
    }

    @Test public void legacyLongPollDoesNotWaitForANonexistentHeartbeat() {
        assertEquals(IGNORE, wakeDelay(false, 3999, 1000, FOREGROUND));
        assertEquals(0, wakeDelay(false, 4000, 1000, FOREGROUND));
        assertEquals(0, wakeDelay(false, 18000, 1000, FOREGROUND));
    }

    @Test public void onlyNetworkEventsNewerThanTheLastReplyInterruptReads() {
        for (boolean stream : new boolean[] {true, false}) {
            assertEquals(0, wakeDelay(stream, 5350, 4999, 5000));
            assertEquals(IGNORE, wakeDelay(stream, 5350, 5100, 5000));
            assertEquals(0, wakeDelay(stream, 5650, 5100, 5300));
        }
    }

    @Test public void callbackListOrderingIsNotARouteChange() {
        List<Integer> original = List.of(1, 2, 3);
        assertTrue(SessionRecovery.sameEntries(original, List.of(2, 3, 1)));
        assertFalse(SessionRecovery.sameEntries(original, List.of(1, 2)));
        assertFalse(SessionRecovery.sameEntries(original, List.of(1, 2, 4)));
        assertFalse(SessionRecovery.sameEntries(original, List.of(1, 2, 2)));
    }

    @Test public void automaticWakesCannotReviveATerminalFailure() {
        SessionRecovery guard = new SessionRecovery();
        guard.failed(false, false, 100, 0);
        assertTrue(guard.blocked());
        assertFalse(guard.expedite(100, 1000));
        assertFalse(guard.expedite(3600000, 30000));
        guard.manualRetry();
        assertFalse(guard.blocked());
        assertTrue(guard.expedite(3600000, 30000));
    }

    @Test public void rateLimitSurvivesWakeBurstsAndManualRefreshUntilItsDeadline() {
        SessionRecovery guard = new SessionRecovery();
        guard.failed(true, true, 100, 8000);
        assertFalse(guard.blocked());
        assertFalse(guard.expedite(200, 8000));
        guard.manualRetry();
        guard.failed(true, true, 400, 3000);
        assertEquals(7700, guard.remaining(400));
        assertFalse(guard.expedite(8099, 8000));
        assertEquals(0, guard.remaining(8100));
        assertTrue(guard.expedite(8100, 8000));
    }

    @Test public void repeatedForegroundAndNetworkSignalsOnlyExpediteOneRetry() {
        SessionRecovery guard = new SessionRecovery();
        guard.failed(true, false, 0, 30000);
        assertTrue(guard.expedite(100, 30000));
        assertFalse(guard.expedite(450, 30000));
        assertFalse(guard.expedite(30099, 30000));
        assertTrue(guard.expedite(30100, 30000));
        guard.connected(1, 30150);
        assertTrue(guard.expedite(30200, 1000));
        assertFalse(guard.expedite(33199, 1000));
        assertTrue(guard.expedite(33200, 1000));
    }

    @Test public void transportLossRequiresTwoConsecutiveFailuresInTheSameEpoch() {
        SessionRecovery guard = new SessionRecovery();
        guard.readFailed(1, true);
        guard.readFailed(2, true);
        assertFalse(guard.transportLost(2));
        guard.readFailed(2, false);
        guard.readFailed(2, true);
        assertFalse(guard.transportLost(2));
        guard.readFailed(2, true);
        assertTrue(guard.transportLost(2));
        assertFalse(guard.transportLost(3));
        guard.connected(2, 3000);
        assertFalse(guard.transportLost(2));
    }

    @Test public void onlyRecentAcknowledgedFramesCountAsLive() {
        SessionRecovery guard = new SessionRecovery();
        assertFalse(guard.recent(1, 0));
        guard.connected(1, 1000);
        assertTrue(guard.recent(1, 21000));
        assertFalse(guard.recent(2, 21000));
        assertFalse(guard.recent(1, 26000));
        guard.readFailed(1, false);
        assertFalse(guard.recent(1, 21000));
    }

    @Test public void rollingOverToTheTrialVpnPreservesOnlyAnExistingProbe() {
        SessionRecovery guard = new SessionRecovery();
        guard.readFailed(4, true);
        assertFalse(guard.mayFinishProbe(4));
        guard.readFailed(4, true);
        guard.networkChanged(1000);
        assertFalse(guard.transportLost(4));
        assertTrue(guard.mayFinishProbe(4));
        assertFalse(guard.mayFinishProbe(5));
        guard.readFailed(4, false);
        assertFalse(guard.mayFinishProbe(4));
        guard.readFailed(4, true);
        guard.readFailed(4, true);
        guard.connected(4, 2100);
        assertFalse(guard.mayFinishProbe(4));
    }

    @Test public void changedNetworkDropsOldEvidenceWithoutClearingTheRateLimit() {
        SessionRecovery guard = new SessionRecovery();
        guard.connected(1, 1000);
        guard.networkChanged(1100);
        assertFalse(guard.recent(1, 1200));
        guard.readFailed(1, true);
        guard.failed(true, true, 1400, 3000);
        guard.networkChanged(1500);
        guard.readFailed(1, true);
        assertFalse(guard.transportLost(1));
        assertEquals(2700, guard.remaining(1700));
        guard.connected(1, 5000);
        guard.networkChanged(4900);
        assertTrue(guard.recent(1, 5100));
    }
}
