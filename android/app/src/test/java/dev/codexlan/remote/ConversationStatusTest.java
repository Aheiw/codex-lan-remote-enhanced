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

    @Test public void liveRequestsOverrideBusyAndOnlySignalsReachCatalog() throws Exception {
        JSONObject thread = new JSONObject("{id:'a',ready:true,metadataOnly:true,activeTurnId:'t',approvals:[{id:'req'}],questions:[{id:'q'}]}");
        JSONObject state = new JSONObject("{catalog:[{id:'a'}],threads:[{id:'removed',ready:true,questions:[{}]}]}");
        state.getJSONArray("threads").put(thread);
        var rows = ChatCatalog.rows(state);
        assertEquals(1, rows.size());
        assertFalse(rows.get(0).has("approvals"));
        assertFalse(rows.get(0).has("questions"));
        assertEquals(ConversationStatus.Task.APPROVAL, ConversationStatus.task(rows.get(0), true, true));
        thread.getJSONArray("approvals").getJSONObject(0).put("submitting", true);
        assertEquals(ConversationStatus.Task.ANSWER, ConversationStatus.task(ChatCatalog.rows(state).get(0), true, false));
        thread.put("ownerPending", true);
        assertEquals(ConversationStatus.Task.RUNNING, ConversationStatus.task(ChatCatalog.rows(state).get(0), true, false));
        thread.put("ready", false);
        assertEquals(ConversationStatus.Task.NONE, ConversationStatus.task(ChatCatalog.rows(state).get(0), false, false));
    }

    @Test public void confirmedWorkOverridesFailureAndPendingHistoryHidesFailure() throws Exception {
        JSONObject failed = new JSONObject("{id:'f',ready:true,historyReady:true,turns:[{status:'failed'}]}");
        assertEquals(ConversationStatus.Task.FAILED, ConversationStatus.signal(failed));
        failed.put("taskSignal", ConversationStatus.signal(failed).name());
        assertEquals(ConversationStatus.Task.RUNNING, ConversationStatus.task(failed, true, true));
        assertEquals(ConversationStatus.Task.FAILED, ConversationStatus.task(failed, false, true));
        failed.put("historyPending", true);
        assertEquals(ConversationStatus.Task.NONE, ConversationStatus.signal(failed));
    }

    @Test public void dismissedAndInactiveQuestionsCannotLeadToAnEmptyAnswerCard() throws Exception {
        JSONObject state = new JSONObject("{computer:'pc',threads:[{id:'a',ready:true,activeTurnId:'t',"
            + "questions:[{id:'q',turnId:'t'},{id:'sent',submitting:true}]}]}");
        JSONObject thread = state.getJSONArray("threads").getJSONObject(0);
        JSONObject question = thread.getJSONArray("questions").getJSONObject(0);
        ChatCatalog.Cache cache = new ChatCatalog.Cache();
        var dismissed = java.util.Set.of(ConversationStatus.dismissalKey("pc", "a", question));
        assertEquals("ANSWER", cache.rows(state).get(0).optString("taskSignal"));
        var hidden = cache.rows(state, dismissed).get(0);
        assertFalse(hidden.has("questions"));
        assertFalse(hidden.has("taskSignal"));
        assertEquals(ConversationStatus.Task.RUNNING, ConversationStatus.task(hidden, true, false));
        state.put("computer", "different");
        assertEquals("ANSWER", cache.rows(state, dismissed).get(0).optString("taskSignal"));
        thread.put("activeTurnId", "");
        assertEquals(ConversationStatus.Task.NONE, ConversationStatus.signal(thread));
    }

    @Test public void openingRechecksTheComputerAndAuthoritativeCatalogEvenWhenEmpty() throws Exception {
        JSONObject state = new JSONObject("{computer:'pc',threads:[{id:'a',ready:true,approvals:[{id:'1'}]}]}");
        assertTrue(ChatCatalog.contains(state, "pc", "a"));
        assertFalse(ChatCatalog.contains(state, "other", "a"));
        assertFalse(ChatCatalog.rows(state).get(0).has("approvals"));
        state.put("catalogAuthoritative", true);
        assertFalse(ChatCatalog.contains(state, "pc", "a"));
        assertTrue(ChatCatalog.rows(state).isEmpty());
        state.put("catalog", new JSONArray());
        assertFalse(ChatCatalog.contains(state, "pc", "a"));
        state.put("catalog", new JSONArray("[{id:'b',taskSignal:'APPROVAL'}]"));
        assertTrue(ChatCatalog.contains(state, "pc", "b"));
        assertFalse(ChatCatalog.contains(state, "pc", "a"));
        assertFalse(ChatCatalog.rows(state).get(0).has("taskSignal"));
    }

    @Test public void booleanOnlyAndUnavailableStatusDoNotInventRequestDetails() throws Exception {
        JSONObject row = new JSONObject("{id:'a'}");
        assertEquals(ConversationStatus.Task.RUNNING, ConversationStatus.task(row, true, false));
        assertEquals(ConversationStatus.Task.NONE, ConversationStatus.task(row, false, false));
        assertEquals("暂无实时任务", ConversationStatus.emptyOverview(true, true, false, false));
        assertEquals("部分任务状态暂不可用", ConversationStatus.emptyOverview(true, false, false, true));
        assertEquals("正在查询任务状态…", ConversationStatus.emptyOverview(true, false, true, false));
        assertEquals("离线，暂无可显示的任务", ConversationStatus.emptyOverview(false, false, false, false));
    }

    @Test public void overviewWithResultsStillExposesPartialLegacyAndOfflineCoverage() {
        assertEquals("全部工作区 · 3 项", ConversationStatus.overviewSummary(3, false, true, false, false, false));
        assertEquals("匹配 · 状态不全", ConversationStatus.overviewSummary(1, true, true, false, false, true));
        assertEquals("匹配 · 查询中…", ConversationStatus.overviewSummary(1, true, true, false, true, true));
        assertEquals("全部工作区 · 仅实时状态", ConversationStatus.overviewSummary(2, false, true, true, true, true));
        assertEquals("全部工作区 · 离线", ConversationStatus.overviewSummary(2, false, false, true, true, true));
    }

    @Test public void submittingRequiresAnUnchangedRequestInTheSameWritableChat() throws Exception {
        for (String field : java.util.List.of("approvals", "questions")) {
            JSONObject expected = new JSONObject("{id:1,turnId:'t',kind:'original'}");
            JSONObject request = new JSONObject(expected.toString());
            JSONObject thread = new JSONObject("{id:'a',ready:true}").put(field, new JSONArray().put(request));
            assertTrue(ConversationStatus.stillPending(thread, "a", field, expected));
            assertFalse(ConversationStatus.stillPending(thread, "b", field, expected));
            assertFalse(ConversationStatus.stillPending(thread.put("writable", false), "a", field, expected));
            thread.put("writable", true);
            for (String key : java.util.List.of("turnId", "kind", "id")) {
                request.put(key, "different");
                assertFalse(ConversationStatus.stillPending(thread, "a", field, expected));
                request.put(key, expected.get(key));
            }
            request.put("submitting", true);
            assertFalse(ConversationStatus.stillPending(thread, "a", field, expected));
            thread.remove(field);
            assertFalse(ConversationStatus.stillPending(thread, "a", field, expected));
        }
    }
}
