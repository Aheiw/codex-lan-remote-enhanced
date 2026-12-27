package dev.codexlan.remote;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class ReplyAppendTest {
    private final String text="x".repeat(4095), extra="\ud840\udc00new";
    private final JSONObject message = new JSONObject().put("type","message").put("id","m").put("text",text);
    private final JSONObject turn = new JSONObject().put("id","t").put("status","inProgress")
        .put("timeline",new JSONArray().put(new JSONObject().put("type","user")).put(message))
        .put("agentMessages",new JSONArray().put(text));
    private final JSONObject chat = new JSONObject().put("id","chat").put("ready",true).put("historyReady",true)
        .put("activeTurnId","t").put("writable",false).put("revision",10).put("turns",new JSONArray().put(turn));
    private final JSONObject previous = new JSONObject().put("version",2).put("selectedThreadId","chat").put("online",true)
        .put("threads",new JSONArray().put(chat)).put("networkPath",new JSONObject().put("route","direct"));
    private final JSONObject change = new JSONObject().put("base",10).put("turn","t").put("id","m")
        .put("length",text.length()).put("sha256",Digests.sha256(text)).put("text",extra);
    private final JSONObject row = new JSONObject().put("id","chat").put("revision",11).put("replyAppend",change);
    private final JSONObject frame = new JSONObject().put("sync","delta").put("version",3).put("baseVersion",2)
        .put("threads",new JSONArray().put(row));
    public ReplyAppendTest() throws Exception {}

    @Test public void onlyTheLatestBodyChangesAndFinishingOrAppendingRendersImmediately() throws Exception {
        String old = previous.toString(), wire = frame.toString();
        JSONObject state = MobileState.merge(previous,frame);
        JSONObject next = state.getJSONArray("threads").getJSONObject(0);
        JSONObject latest = next.getJSONArray("turns").getJSONObject(0);
        assertFalse(next.getBoolean("writable"));
        assertEquals("direct",state.getJSONObject("networkPath").getString("route"));
        assertEquals(11,next.getInt("revision"));
        assertEquals(text+extra,latest.getJSONArray("timeline").getJSONObject(1).getString("text"));
        assertEquals(text+extra,latest.getJSONArray("agentMessages").getString(0));
        assertEquals(old,previous.toString());
        assertEquals(wire,frame.toString());
        assertTrue(RenderGate.replyChanged(null,chat));
        assertTrue(RenderGate.replyChanged(chat,next));
        assertFalse(RenderGate.replyChanged(chat,new JSONObject(chat.toString())));
        assertTrue(RenderGate.replyChanged(next,MobileState.copyFields(next).put("activeTurnId","")));
        assertThrows(MobileState.SnapshotRequired.class,()->MobileState.merge(state,frame));
    }

    @Test public void bodyOnlyChangeSkipsStatusScanButCompletionStillAlerts() throws Exception {
        JSONObject state = MobileState.merge(previous, frame);
        MobileState.Changes streaming = MobileState.changes(previous, state);
        assertFalse(streaming.turnFinished);
        assertEquals(0, streaming.alerts.length());

        JSONObject approvalThread = MobileState.copyFields(state.getJSONArray("threads").getJSONObject(0))
            .put("approvals", new JSONArray().put(new JSONObject().put("id", "approval")));
        JSONObject approvalState = MobileState.copyFields(state)
            .put("threads", new JSONArray().put(approvalThread));
        MobileState.Changes approval = MobileState.changes(state, approvalState);
        assertEquals(1, approval.alerts.length());
        assertEquals("approval", approval.alerts.getJSONObject(0).getString("kind"));

        JSONObject beforeThread = state.getJSONArray("threads").getJSONObject(0);
        JSONObject beforeTurn = beforeThread.getJSONArray("turns").getJSONObject(0);
        JSONObject completedTurn = MobileState.copyFields(beforeTurn).put("status", "completed");
        JSONObject completedThread = MobileState.copyFields(beforeThread)
            .put("activeTurnId", "")
            .put("turns", new JSONArray().put(completedTurn));
        JSONObject completed = MobileState.copyFields(state)
            .put("threads", new JSONArray().put(completedThread));
        MobileState.Changes finished = MobileState.changes(state, completed);
        assertTrue(finished.turnFinished);
        assertEquals(1, finished.alerts.length());
        assertEquals("result", finished.alerts.getJSONObject(0).getString("kind"));
    }

    @Test public void historyReorderStillScansACompletedActiveTurn() throws Exception {
        JSONObject oldTurn = MobileState.copyFields(turn);
        JSONObject active = MobileState.copyFields(turn).put("id", "active").put("status", "inProgress")
            .put("startedAtMs", 2000L);
        JSONObject beforeThread = new JSONObject().put("id", "chat").put("ready", true)
            .put("historyReady", true).put("activeTurnId", "active")
            .put("turns", new JSONArray().put(oldTurn).put(active));
        JSONObject before = new JSONObject().put("version", 1).put("online", true)
            .put("threads", new JSONArray().put(beforeThread));
        JSONObject finishedActive = MobileState.copyFields(active).put("status", "completed");
        JSONObject afterThread = MobileState.copyFields(beforeThread).put("activeTurnId", "")
            .put("turns", new JSONArray().put(finishedActive).put(oldTurn));
        JSONObject after = new JSONObject().put("version", 2).put("online", true)
            .put("threads", new JSONArray().put(afterThread));
        MobileState.Changes changes = MobileState.changes(before, after);
        assertTrue(changes.turnFinished);
        assertEquals(1, changes.alerts.length());
        assertEquals("active", changes.alerts.getJSONObject(0).getString("turnId"));
    }

    @Test public void threadReorderFallsBackToIdLookup() throws Exception {
        JSONObject active = MobileState.copyFields(turn).put("id", "active").put("status", "inProgress")
            .put("startedAtMs", 2000L);
        JSONObject first = new JSONObject().put("id", "first").put("ready", true)
            .put("historyReady", true).put("activeTurnId", "active")
            .put("turns", new JSONArray().put(active));
        JSONObject second = new JSONObject().put("id", "second").put("ready", true)
            .put("historyReady", true).put("turns", new JSONArray().put(MobileState.copyFields(turn).put("status", "completed")));
        JSONObject before = new JSONObject().put("version", 1).put("online", true)
            .put("threads", new JSONArray().put(first).put(second));
        JSONObject finished = MobileState.copyFields(first).put("activeTurnId", "")
            .put("turns", new JSONArray().put(MobileState.copyFields(active).put("status", "completed")));
        JSONObject after = new JSONObject().put("version", 2).put("online", true)
            .put("threads", new JSONArray().put(second).put(finished));
        MobileState.Changes changes = MobileState.changes(before, after);
        assertTrue(changes.turnFinished);
        assertEquals(1, changes.alerts.length());
        assertEquals("first", changes.alerts.getJSONObject(0).getString("threadId"));
    }

    @Test public void invalidDeltasRequestFullSync() throws Exception {
        for (String key : new String[]{"turn","id","length","sha256","base","text"}) {
            Object original = change.remove(key);
            assertThrows(MobileState.SnapshotRequired.class,()->MobileState.merge(previous,frame));
            change.put(key,original);
        }
        for (String key : new String[]{"selectedThreadId","online"}) {
            JSONObject stale = MobileState.copyFields(previous).put(key,key.equals("online") ? false : "another");
            assertThrows(MobileState.SnapshotRequired.class,()->MobileState.merge(stale,frame));
        }
        assertThrows(MobileState.SnapshotRequired.class,()->MobileState.merge(previous,MobileState.copyFields(frame).put("sync","full")));
        row.put("writable",true);
        assertThrows(MobileState.SnapshotRequired.class,()->MobileState.merge(previous,frame));
        row.remove("writable");
        change.put("sha256",Digests.sha256("wrong"));
        assertThrows(MobileState.SnapshotRequired.class,()->MobileState.merge(previous,frame));
        change.put("sha256",Digests.sha256(text));
        for (String invalid : new String[]{"", "x".repeat(4097),"\udc00","in\ud800valid","x\ud840"}) {
            change.put("text",invalid);
            assertThrows(MobileState.SnapshotRequired.class,()->MobileState.merge(previous,frame));
        }
    }

    @Test public void onlyActiveConfirmedStateCanReceiveTextOnlyUpdates() throws Exception {
        for (String field : new String[]{"online", "selectedThreadId"}) {
            JSONObject cached = MobileState.copyFields(previous);
            cached.remove(field);
            assertThrows(MobileState.SnapshotRequired.class, () -> MobileState.merge(cached, frame));
        }
        for (String field : new String[]{"approvals", "questions"}) {
            chat.put(field, new JSONArray().put(new JSONObject()));
            assertThrows(MobileState.SnapshotRequired.class, () -> MobileState.merge(previous, frame));
            chat.remove(field);
        }
        row.put("revision", Float.valueOf(12.5f));
        assertThrows(MobileState.SnapshotRequired.class, () -> MobileState.merge(previous, frame));
    }
}
