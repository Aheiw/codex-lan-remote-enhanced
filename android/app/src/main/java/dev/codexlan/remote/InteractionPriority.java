package dev.codexlan.remote;

import java.util.ArrayDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;

/** Short, shared gaps in bulk I/O for chat commands. No executor or socket ownership. */
final class InteractionPriority {
    private static final Scheduler SHARED = new Scheduler(System::nanoTime, LockSupport::parkNanos);

    private InteractionPriority() {}

    static void signal(String op) { SHARED.signal(op); }
    static Scope begin(String op) { return SHARED.begin(op); }
    static void yieldTransfer() { SHARED.yieldTransfer(); }
    static boolean progressDue(long elapsedMs, boolean complete) { return SHARED.progressDue(elapsedMs, complete); }

    private static boolean interactive(String op) {
        return op != null && switch (op) {
            case "start", "steer", "continue", "history-edit", "queue", "queue-edit", "queue-resume", "queue-send-now",
                 "approve", "answer", "interrupt" -> true;
            default -> false;
        };
    }

    static final class Scope implements AutoCloseable {
        private static final Scope NONE = new Scope(null, 0, 0);
        private final Scheduler owner;
        private final long origin, until;

        private Scope(Scheduler owner, long origin, long until) {
            this.owner = owner;
            this.origin = origin;
            this.until = until;
        }

        @Override public void close() {
            if (owner != null) owner.finish(this);
        }
    }

    static final class Scheduler {
        private static final long QUEUED = TimeUnit.MILLISECONDS.toNanos(64);
        private static final long SENDING = TimeUnit.MILLISECONDS.toNanos(384);
        private static final long PERIOD = TimeUnit.MILLISECONDS.toNanos(32);
        private static final long GAP = TimeUnit.MILLISECONDS.toNanos(10);

        private final LongSupplier clock;
        private final LongConsumer park;
        // POST deadlines are ordered by creation. File workers only read the latest deadline.
        private final ArrayDeque<Scope> sending = new ArrayDeque<>();
        private Scope queued;
        private volatile Scope current;
        private long origin, nextBurst;
        private boolean initialized;

        Scheduler(LongSupplier clock, LongConsumer park) {
            this.clock = clock;
            this.park = park;
        }

        private long startWindow() {
            long now = clock.getAsLong();
            if (!initialized || now - nextBurst >= 0) {
                origin = now;
                initialized = true;
            }
            return now;
        }

        synchronized void signal(String op) {
            if (!interactive(op)) return;
            long now = startWindow();
            queued = new Scope(null, origin, now + QUEUED);
            publish(now);
        }

        synchronized Scope begin(String op) {
            if (!interactive(op)) return Scope.NONE;
            long now = startWindow();
            queued = null;
            Scope scope = new Scope(this, origin, now + SENDING);
            sending.addLast(scope);
            publish(now);
            return scope;
        }

        private synchronized void finish(Scope scope) {
            if (sending.remove(scope)) publish(clock.getAsLong());
        }

        private void publish(long now) {
            while (!sending.isEmpty() && now - sending.peekFirst().until >= 0) sending.removeFirst();
            if (queued != null && now - queued.until >= 0) queued = null;
            Scope latest = sending.peekLast();
            if (queued != null && (latest == null || queued.until - latest.until > 0)) latest = queued;
            // Do not restart the gap until there has been a full idle period between bursts.
            if (latest != null) nextBurst = latest.until + PERIOD;
            else if (current != null && now - current.until < 0) nextBurst = now + PERIOD;
            current = latest;
        }

        private synchronized void expire(Scope observed) {
            if (current == observed) {
                sending.clear();
                queued = current = null;
            }
        }

        boolean progressDue(long elapsedMs, boolean complete) {
            if (complete || elapsedMs >= 600) return true;
            if (elapsedMs < 300) return false;
            Scope scope = current;
            return scope == null || clock.getAsLong() - scope.until >= 0;
        }

        void yieldTransfer() {
            Scope scope = current;
            if (scope == null || Thread.currentThread().isInterrupted()) return;
            long now = clock.getAsLong();
            long remaining = scope.until - now;
            if (remaining <= 0) {
                expire(scope);
                return;
            }
            // Fast commands finish in the first period. Parking file workers immediately
            // increased both command and upload latency on uncongested connections.
            long age = now - scope.origin;
            if (age < PERIOD) return;
            long delay = GAP - age % PERIOD;
            if (delay > 0) park.accept(Math.min(remaining, delay));
        }
    }
}
