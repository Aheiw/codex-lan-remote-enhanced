package dev.codexlan.remote;

import java.util.Objects;

final class SyncWaitTracker {
    private String threadId;
    private long epoch;
    private long startedAt;
    private boolean pending;

    synchronized void waiting(String nextThreadId, long nextEpoch, long nowMillis) {
        if (pending && Objects.equals(threadId, nextThreadId) && epoch == nextEpoch) return;
        threadId = nextThreadId;
        epoch = nextEpoch;
        startedAt = nowMillis;
        pending = true;
    }

    synchronized long ready(String readyThreadId, long readyEpoch, long nowMillis) {
        if (!pending || !Objects.equals(threadId, readyThreadId) || epoch != readyEpoch) {
            reset();
            return -1;
        }
        long elapsed = Math.max(0, nowMillis - startedAt);
        reset();
        return elapsed;
    }

    synchronized void reset() {
        threadId = null;
        epoch = 0;
        startedAt = 0;
        pending = false;
    }
}
