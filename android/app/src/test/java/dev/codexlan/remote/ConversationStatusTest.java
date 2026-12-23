package dev.codexlan.remote;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class ConversationStatusTest {
    @Test public void partialSelectionDoesNotClearConfirmedWork() throws Exception {
        JSONObject row=new JSONObject().put("id","chat").put("ready",true).put("activeTurnId","");
        for(String flag:new String[]{"metadataOnly","historyPending"}){
            row.put(flag,true);
            assertTrue(ConversationStatus.working(row,"chat",java.util.Map.of("chat",true)));
            row.remove(flag);
        }
        assertFalse(ConversationStatus.working(row,"chat",java.util.Map.of("chat",true)));
    }
    @Test public void aCachedTurnCannotKeepTheSpinnerRunning() throws Exception {
        JSONObject state = new JSONObject()
            .put("catalog", new JSONArray().put(new JSONObject().put("id", "chat").put("name", "Chat")))
            .put("threads", new JSONArray().put(new JSONObject()
                .put("id", "chat").put("ready", false).put("historyReady", true)
                .put("activeTurnId", "turn-1").put("runtimeStatus", "active")));

        JSONObject row = ChatCatalog.rows(state).get(0);
        assertEquals("turn-1", row.getString("activeTurnId"));
        assertFalse(ConversationStatus.working(row));
        assertTrue(ConversationStatus.working(row, "other", java.util.Map.of("chat", true)));
    }

    @Test public void sidebarReadOverridesBothStaleBusyAndStaleIdleWithoutChangingSelection() throws Exception {
        JSONObject row = new JSONObject().put("id", "chat").put("ready", true).put("activeTurnId","old");
        assertFalse(ConversationStatus.working(row, "other", java.util.Map.of()));
        assertFalse(ConversationStatus.working(row, "other", java.util.Map.of("chat", false)));
        assertTrue(ConversationStatus.working(row, "chat", java.util.Map.of("chat", false)));
        row.put("activeTurnId","");
        assertTrue(ConversationStatus.working(row, "other", java.util.Map.of("chat", true)));
        assertFalse(ConversationStatus.working(row, "other", java.util.Map.of()));
        assertTrue(ConversationStatus.working(new JSONObject().put("id","new"), "chat", java.util.Map.of("new", true)));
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
