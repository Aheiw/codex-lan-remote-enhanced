package dev.codexlan.remote;

/** Coalesces streaming render requests while preserving the newest pending revision. */
final class RichRenderQueue {
    enum Action { WAIT, POST_FRAME, COALESCED, RENDER_NOW }

    private boolean dirty;
    private boolean scheduled;

    Action request(boolean ready, boolean streaming) {
        dirty = true;
        if (!ready) return Action.WAIT;
        if (!streaming) {
            dirty = false;
            scheduled = false;
            return Action.RENDER_NOW;
        }
        if (scheduled) return Action.COALESCED;
        scheduled = true;
        return Action.POST_FRAME;
    }

    boolean onFrame() {
        if (!scheduled) return false;
        scheduled = false;
        if (!dirty) return false;
        dirty = false;
        return true;
    }

    boolean flush() {
        if (!dirty) return false;
        dirty = false;
        scheduled = false;
        return true;
    }

    boolean hasPending() {
        return dirty;
    }

    void detach() {
        scheduled = false;
    }

    void dispose() {
        dirty = false;
        scheduled = false;
    }
}
