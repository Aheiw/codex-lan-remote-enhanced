package dev.codexlan.remote;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class ConversationStatusTest {
    @Test public void catalogRowsRetainLiveActivityMetadata() throws Exception {
        JSONObject state = new JSONObject()
            .put("catalog", new JSONArray().put(new JSONObject().put("id", "chat").put("name", "Chat")))
            .put("threads", new JSONArray().put(new JSONObject()
                .put("id", "chat").put("ready", false).put("historyReady", true)
                .put("activeTurnId", "turn-1").put("runtimeStatus", "active")));

        JSONObject row = ChatCatalog.rows(state).get(0);
        assertEquals("turn-1", row.getString("activeTurnId"));
        assertTrue(ConversationStatus.working(row));
    }

    @Test public void explicitIdleTurnOverridesStaleRuntimeStatus() throws Exception {
        assertFalse(ConversationStatus.working(new JSONObject()
            .put("activeTurnId", "").put("runtimeStatus", "active")));
        assertTrue(ConversationStatus.working(new JSONObject().put("runtimeStatus", "active")));
        assertFalse(ConversationStatus.working(new JSONObject().put("runtimeStatus", "idle")));
        assertFalse(ConversationStatus.working(null));
    }

    @Test public void unreadOnlyAppliesToAnotherConversation() {
        assertTrue(ConversationUnread.shouldMarkUnread("background", "current"));
        assertFalse(ConversationUnread.shouldMarkUnread("current", "current"));
        assertFalse(ConversationUnread.shouldMarkUnread("", "current"));
        assertFalse(ConversationUnread.shouldMarkUnread(null, "current"));
    }
}
