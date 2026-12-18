package dev.codexlan.remote;

import org.junit.Test;
import static org.junit.Assert.*;

public class RichRenderQueueTest {
    @Test public void streamingRequestsCoalesceToOneFrameAndRenderLatestState() {
        RichRenderQueue queue = new RichRenderQueue();
        assertEquals(RichRenderQueue.Action.POST_FRAME, queue.request(true, true));
        assertEquals(RichRenderQueue.Action.COALESCED, queue.request(true, true));
        assertEquals(RichRenderQueue.Action.COALESCED, queue.request(true, true));
        assertTrue(queue.onFrame());
        assertFalse(queue.onFrame());
        assertFalse(queue.hasPending());
    }

    @Test public void completionRendersImmediatelyAndCancelsQueuedFrame() {
        RichRenderQueue queue = new RichRenderQueue();
        assertEquals(RichRenderQueue.Action.POST_FRAME, queue.request(true, true));
        assertEquals(RichRenderQueue.Action.RENDER_NOW, queue.request(true, false));
        assertFalse(queue.onFrame());
        assertFalse(queue.hasPending());
    }

    @Test public void flushConsumesQueuedWorkForOneImmediateRender() {
        RichRenderQueue queue = new RichRenderQueue();
        assertEquals(RichRenderQueue.Action.POST_FRAME, queue.request(true, true));
        assertTrue(queue.flush());
        assertFalse(queue.onFrame());
        assertFalse(queue.flush());
        assertFalse(queue.hasPending());
    }

    @Test public void notReadyAndDetachedUpdatesStayPendingUntilReattached() {
        RichRenderQueue queue = new RichRenderQueue();
        assertEquals(RichRenderQueue.Action.WAIT, queue.request(false, true));
        assertTrue(queue.hasPending());
        assertEquals(RichRenderQueue.Action.POST_FRAME, queue.request(true, true));
        queue.detach();
        assertFalse(queue.onFrame());
        assertTrue(queue.hasPending());
        assertEquals(RichRenderQueue.Action.POST_FRAME, queue.request(true, true));
        assertTrue(queue.onFrame());
    }

    @Test public void disposeDropsPendingWork() {
        RichRenderQueue queue = new RichRenderQueue();
        assertEquals(RichRenderQueue.Action.POST_FRAME, queue.request(true, true));
        queue.dispose();
        assertFalse(queue.onFrame());
        assertFalse(queue.hasPending());
    }
}
