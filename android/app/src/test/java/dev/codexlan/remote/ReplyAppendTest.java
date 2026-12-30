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

    private final ChatRows.History history = new ChatRows.History();
    private final SentMessages sent = new SentMessages();
    private JSONObject displayed;

    private void render(JSONObject state, JSONObject page, String expected) throws Exception {
        JSONObject thread = state.getJSONArray("threads").getJSONObject(0);
        displayed = MobileState.forDisplay(thread, "chat", false, displayed);
        JSONObject transcript = sent.project(displayed, page);
        var rows = ProcessRows.prepare(ChatRows.build(transcript, history));
        var messages = rows.stream().filter(item -> "message".equals(item.type)).toList();
        assertEquals(1, messages.size());
        assertEquals(expected, messages.get(0).data.getString("text"));
        assertEquals(thread.optBoolean("writable"), displayed.optBoolean("writable"));
        assertSame(thread.optJSONArray("approvals"), displayed.optJSONArray("approvals"));
    }

    private JSONObject receive(JSONObject prior, JSONObject thread) throws Exception {
        JSONObject incoming = new JSONObject().put("version", prior.optLong("version") + 1)
            .put("threads", new JSONArray().put(thread));
        return MobileState.merge(prior, incoming).put("online", true);
    }

    private JSONObject snapshot(String status, String body) throws Exception {
        JSONObject update = new JSONObject(chat.toString()).put("activeTurnId","").put("revision",11)
            .put("turnOrder",new JSONArray().put("t"));
        JSONObject latest = update.getJSONArray("turns").getJSONObject(0).put("status",status);
        if (body == null) {
            latest.put("agentMessages",new JSONArray()).getJSONArray("timeline").remove(1);
        } else {
            latest.put("agentMessages",new JSONArray().put(body)).getJSONArray("timeline").getJSONObject(1).put("text",body);
        }
        return update;
    }

    @Test public void completedReplySurvivesRepeatedShortOrMissingStopSnapshotsWithoutChangingWireState() throws Exception {
        turn.put("status","completed").put("startedAtMs",1000);
        chat.put("activeTurnId","");
        render(previous,null,text);
        JSONObject state = previous;
        for (String status : new String[]{"interrupted","cancelled","completed"}) {
            for (String body : new String[]{text.substring(0,2000),null}) {
                JSONObject update = snapshot(status,body).put("revision",state.getInt("version")+10);
                state = receive(state,update);
                String wire = state.toString();
                render(state,null,text);
                assertEquals(wire,state.toString());
                JSONObject shown = displayed.getJSONArray("turns").getJSONObject(0);
                assertEquals("completed",shown.getString("status"));
                assertEquals(text,shown.getJSONArray("agentMessages").getString(0));
                assertFalse(ChatRows.build(displayed,history).stream().anyMatch(item -> "notice".equals(item.type)));
            }
        }
        render(receive(state,snapshot("completed",text+extra)),null,text+extra);
        assertFalse(displayed.optBoolean("retainingReply"));
    }

    @Test public void completedReplyYieldsToEditsNewAttemptsNewMessagesAndActualFailures() throws Exception {
        turn.put("status","completed").put("startedAtMs",1000);
        chat.put("activeTurnId","");
        for (String change : new String[]{"edit","start","message","turn","input","failure","error","reword","full"}) {
            displayed = null;
            render(previous,null,text);
            String body = change.equals("reword") ? "new answer" : change.equals("full") ? text : "x";
            JSONObject update = snapshot("interrupted",body);
            JSONObject latest = update.getJSONArray("turns").getJSONObject(0);
            switch (change) {
                case "edit" -> update.put("historyRevision",1);
                case "start" -> latest.put("startedAtMs",2000);
                case "message" -> latest.getJSONArray("timeline").getJSONObject(1).put("id","another");
                case "turn" -> {
                    latest.put("id","new");
                    update.put("turnOrder",new JSONArray().put("new"));
                }
                case "input" -> latest.put("input","changed");
                case "failure" -> latest.put("status","failed");
                case "error" -> latest.put("failureReason","network");
            }
            render(receive(previous,update),null,body);
            assertEquals(change,latest.getString("status"),displayed.getJSONArray("turns").getJSONObject(0).getString("status"));
            assertTrue(change,ChatRows.build(displayed,history).stream().anyMatch(item -> "notice".equals(item.type)));
        }
    }

    @Test public void aRealStopDuringStreamingStillShowsTheStopNotice() throws Exception {
        render(previous,null,text);
        render(receive(previous,snapshot("cancelled","x")),null,"x");
        assertTrue(ChatRows.build(displayed,history).stream().anyMatch(item ->
            "notice".equals(item.type) && "任务已停止".equals(item.data.optString("title"))));
    }

    @Test public void reconnectKeepsReadingThroughAPagedPrefixAndVerifiedAppends() throws Exception {
        JSONObject page = new JSONObject().put("id","chat").put("nextCursor","more")
            .put("turns",new JSONArray().put(new JSONObject().put("id","old").put("input","older")).put(turn));
        JSONObject state = MobileState.merge(previous,frame).put("online",true);
        JSONObject current = state.getJSONArray("threads").getJSONObject(0);
        current.put("writable",true).put("approvals",new JSONArray().put(new JSONObject().put("id","old")));
        render(state,page,text+extra);
        JSONObject unavailable = new JSONObject().put("id","chat").put("ready",false)
            .put("liveSyncStatus","disconnected").put("turns",new JSONArray());
        state = receive(state,unavailable);
        render(state,page,text+extra);
        JSONObject resumed = MobileState.copyFields(chat).put("historyPartial",true)
            .put("recentTurnOrder",new JSONArray().put("t")).put("ownerPending",true);
        state = receive(state,resumed);
        render(state,page,text+extra);
        state = receive(state,resumed.put("ownerPending",false));
        render(state,page,text+extra);
        JSONObject raw = state.getJSONArray("threads").getJSONObject(0).getJSONArray("turns").getJSONObject(0);
        assertEquals(text,raw.getJSONArray("agentMessages").getString(0));
        assertEquals(text,raw.getJSONArray("timeline").getJSONObject(1).getString("text"));
        frame.put("baseVersion",state.getInt("version")).put("version",state.getInt("version")+1);
        change.put("text",extra.substring(0,2));
        state = MobileState.merge(state,frame).put("online",true);
        render(state,page,text+extra);
        String intermediate = text+extra.substring(0,2);
        change.put("text","new!").put("base",11).put("length",intermediate.length()).put("sha256",Digests.sha256(intermediate));
        row.put("revision",12);
        frame.put("baseVersion",state.getInt("version")).put("version",state.getInt("version")+1);
        state = MobileState.merge(state,frame);
        render(state,page,text+extra+"!");
        JSONObject finished = new JSONObject(chat.toString()).put("activeTurnId","").put("turnOrder",new JSONArray().put("t"));
        finished.getJSONArray("turns").getJSONObject(0).put("status","completed");
        render(receive(state,finished),null,text);
    }

    @Test public void legacyResumptionDoesNotBlankTheMessageOrBorrowItForAnotherAttempt() throws Exception {
        turn.put("startedAtMs",1000);
        JSONObject offline = MobileState.offline(previous);
        render(offline,null,text);
        JSONObject empty = new JSONObject(chat.toString()).put("turnOrder",new JSONArray().put("t"));
        JSONObject latest = empty.getJSONArray("turns").getJSONObject(0);
        latest.put("agentMessages",new JSONArray()).getJSONArray("timeline").remove(1);
        render(receive(offline,empty),null,text);
        assertEquals(1,latest.getJSONArray("timeline").length());
        latest.put("startedAtMs",2000).put("agentMessages",new JSONArray().put("x"));
        latest.getJSONArray("timeline").put(MobileState.copyFields(message).put("text","x"));
        render(receive(offline,empty),null,"x");
    }

    @Test public void restoredPrefixUsesTheWireBodyEvenWhileALongerReplyIsVisible() throws Exception {
        String prefix = text+"y";
        String shown = prefix+" visible";
        JSONObject offline = MobileState.offline(previous);
        JSONObject before = offline.getJSONArray("threads").getJSONObject(0).getJSONArray("turns").getJSONObject(0);
        before.put("agentMessages",new JSONArray().put(shown)).put("timeline",new JSONArray()
            .put(new JSONObject().put("type","user")).put(MobileState.copyFields(message).put("text",shown)));
        render(offline,null,shown);
        JSONObject shorter = new JSONObject(chat.toString()).put("turnOrder",new JSONArray().put("t"));
        JSONObject latest = shorter.getJSONArray("turns").getJSONObject(0);
        latest.put("agentMessages",new JSONArray().put(prefix)).getJSONArray("timeline").getJSONObject(1).put("text",prefix);
        JSONObject raw = receive(offline,shorter);
        render(raw,null,shown);
        JSONObject delta = new JSONObject(shorter.toString());
        JSONObject part = delta.getJSONArray("turns").getJSONObject(0);
        part.put("replyPrefix",new JSONObject().put("length",4096).put("sha256",Digests.sha256(prefix)))
            .put("repliesFromTimeline",1).getJSONArray("timeline").getJSONObject(1).put("text"," visible now");
        JSONObject update = new JSONObject().put("sync","delta").put("version",4).put("baseVersion",3)
            .put("threads",new JSONArray().put(delta));
        render(MobileState.merge(raw,update),null,shown+" now");
        assertEquals(prefix,raw.getJSONArray("threads").getJSONObject(0).getJSONArray("turns")
            .getJSONObject(0).getJSONArray("agentMessages").getString(0));
    }

    @Test public void aHistoryRevisionOrDifferentMessageCanShortenAnActiveReplyImmediately() throws Exception {
        JSONObject offline = MobileState.offline(previous);
        JSONObject shorter = new JSONObject(chat.toString()).put("turnOrder",new JSONArray().put("t"));
        JSONObject latest = shorter.getJSONArray("turns").getJSONObject(0);
        latest.put("agentMessages",new JSONArray().put("x")).getJSONArray("timeline").getJSONObject(1).put("text","x");
        render(offline,null,text);
        render(receive(offline,shorter.put("historyRevision",1)),null,"x");
        render(offline,null,text);
        shorter.remove("historyRevision");
        latest.getJSONArray("timeline").getJSONObject(1).put("id","new");
        render(receive(offline,shorter),null,"x");
    }

    @Test public void anotherDisconnectWhileCatchingUpKeepsTheDisplayedBodyAndDropsControls() throws Exception {
        JSONObject streamed = MobileState.merge(previous,frame);
        JSONObject offline = MobileState.offline(streamed);
        render(offline,null,text+extra);
        JSONObject shortBody = receive(offline,chat);
        render(shortBody,null,text+extra);
        JSONObject disconnected = MobileState.offline(shortBody);
        render(disconnected,null,text+extra);
        assertEquals("",MobileState.activeTurnId(displayed));
        assertEquals(0,displayed.getJSONArray("approvals").length());
        JSONObject pending = MobileState.copyFields(chat).put("ownerPending",true).put("activeTurnId","");
        render(receive(disconnected,pending),null,text+extra);
        render(receive(disconnected,chat),null,text+extra);
        assertEquals(text,message.getString("text"));
        assertEquals(text,MobileState.forDisplay(chat,"chat",false,null).getJSONArray("turns")
            .getJSONObject(0).getJSONArray("agentMessages").getString(0));
    }

    @Test public void aPreviewCannotConsumeTheRevisionOfAnIncomingEdit() throws Exception {
        JSONObject offline = MobileState.offline(MobileState.merge(previous,frame));
        render(offline,null,text+extra);
        JSONObject update = MobileState.copyFields(chat).put("historyRevision",1)
            .put("turnOrder",new JSONArray().put("t"));
        JSONObject pending = receive(offline,MobileState.copyFields(update).put("ownerPending",true));
        render(pending,null,text+extra);
        render(receive(pending,update),null,text);
        assertEquals(1,displayed.getInt("historyRevision"));
    }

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
