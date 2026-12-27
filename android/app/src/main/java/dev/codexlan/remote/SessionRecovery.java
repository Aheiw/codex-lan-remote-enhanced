package dev.codexlan.remote;

/** Timing for the single state reader. All timestamps include time spent asleep. */
final class SessionRecovery {
    static final long FOREGROUND = -1;
    static final long IGNORE = -1;
    // The gateway sends a frame or a heartbeat every 10s. Allow a little delivery jitter.
    private static final long STREAM_IDLE_MS = 12000;
    private static final long POLL_IDLE_MS = 3000;

    static boolean sameEntries(java.util.List<?> before, java.util.List<?> after) {
        return before.equals(after) || (before.size() == after.size()
            && new java.util.HashSet<>(before).equals(new java.util.HashSet<>(after)));
    }

    /** Zero means retire the idle read now. A positive value is a one-shot recheck. */
    static long wakeDelay(boolean streaming, long now, long lastFrame, long networkChange) {
        if (networkChange != FOREGROUND) {
            // A frame received during callback debounce already confirmed the reader.
            return lastFrame > networkChange ? IGNORE : 0;
        }
        long idle = now - lastFrame;
        if (streaming) return Math.max(0, STREAM_IDLE_MS - idle);
        // Old plugins can hold an unchanged `after` request for 20s and send no heartbeat.
        return idle >= POLL_IDLE_MS ? 0 : IGNORE;
    }

    private boolean blocked;
    private long limitedUntil;
    private long nextEarlyRetry;
    private long observedEpoch = -1;
    private long lastFrameAt = -1;
    private int transportFailures;
    private boolean confirmedLoss;

    synchronized void failed(boolean retryable, boolean limited, long now, long delay) {
        if (!retryable) blocked = true;
        if (limited) limitedUntil = Math.max(limitedUntil, now + delay);
    }

    synchronized boolean blocked() { return blocked; }

    synchronized long remaining(long now) { return Math.max(0, limitedUntil - now); }

    synchronized void manualRetry() {
        blocked = false;
        confirmedLoss = false;
        transportFailures = 0;
        nextEarlyRetry = 0;
        // A selection change or even a manual refresh must respect HTTP 429.
    }

    synchronized void connected(long epoch, long now) {
        observedEpoch = epoch;
        lastFrameAt = now;
        transportFailures = 0;
        confirmedLoss = false;
        nextEarlyRetry = 0;
    }

    synchronized void readFailed(long epoch, boolean transport) {
        if (observedEpoch != epoch || !transport) {
            transportFailures = 0;
            confirmedLoss = false;
        }
        if (transport && ++transportFailures >= 2) confirmedLoss = true;
        observedEpoch = epoch;
        lastFrameAt = -1;
    }

    synchronized void networkChanged(long now) {
        transportFailures = 0;
        if (lastFrameAt <= now) lastFrameAt = -1;
    }

    synchronized long lastFrameAt() { return lastFrameAt; }

    // Allow the legacy gateway's 20s long poll, but never treat an old cached snapshot as live.
    synchronized boolean recent(long epoch, long now) {
        return epoch == observedEpoch && lastFrameAt >= 0 && now >= lastFrameAt && now - lastFrameAt < 25000;
    }

    synchronized boolean transportLost(long epoch) {
        return epoch == observedEpoch && transportFailures >= 2;
    }

    // A provisional VPN can itself change the default network. A controller already
    // verifying it still checks the physical network; this must never start a new trial.
    synchronized boolean mayFinishProbe(long epoch) {
        return !blocked && epoch == observedEpoch && confirmedLoss;
    }

    synchronized boolean expedite(long now, long backoff) {
        if (blocked || now < limitedUntil || now < nextEarlyRetry) return false;
        nextEarlyRetry = now + Math.max(3000, backoff);
        return true;
    }
}
