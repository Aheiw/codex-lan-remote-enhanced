package dev.codexlan.remote;

import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

/** Captures and writes the latest history snapshot off the caller thread. */
final class AsyncHistorySnapshotWriter {
    interface Source { String capture() throws Exception; }
    interface Sink { void save(String snapshot) throws Exception; }
    interface Listener { void onComplete(Exception error); }

    private final Executor executor;
    private final Source source;
    private final Sink sink;
    private final Listener listener;
    private final AtomicBoolean requested = new AtomicBoolean();
    private final AtomicBoolean running = new AtomicBoolean();

    AsyncHistorySnapshotWriter(Executor executor, Source source, Sink sink, Listener listener) {
        this.executor = executor;
        this.source = source;
        this.sink = sink;
        this.listener = listener;
    }

    void request() {
        requested.set(true);
        schedule();
    }

    private void schedule() {
        if (!running.compareAndSet(false, true)) return;
        try {
            executor.execute(this::drain);
        } catch (RuntimeException rejected) {
            requested.set(false);
            running.set(false);
            listener.onComplete(rejected);
        }
    }

    private void drain() {
        try {
            while (requested.getAndSet(false)) {
                try {
                    String snapshot = source.capture();
                    if (snapshot == null) continue;
                    sink.save(snapshot);
                    listener.onComplete(null);
                } catch (Exception error) {
                    listener.onComplete(error);
                }
            }
        } finally {
            running.set(false);
            if (requested.get()) schedule();
        }
    }
}
