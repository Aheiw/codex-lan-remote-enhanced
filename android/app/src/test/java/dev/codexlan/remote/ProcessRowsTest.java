package dev.codexlan.remote;

import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class ProcessRowsTest {
    private static List<ChatRows.Row> rows(JSONArray timeline) throws Exception {
        JSONObject turn = new JSONObject().put("id","t").put("status","inProgress").put("timeline",timeline);
        return ProcessRows.prepare(ChatRows.build(new JSONObject().put("id","chat").put("activeTurnId","t")
            .put("turns",new JSONArray().put(turn))));
    }

    private static JSONObject item(String id, String type) throws Exception {
        return new JSONObject().put("id",id).put("type",type).put("text",id);
    }

    private static JSONObject completed(String id) throws Exception {
        return new JSONObject().put("id", id).put("status", "completed")
            .put("timeline", new JSONArray().put(item(id, "message")));
    }

    @Test public void replySignaturesShareTextButCompareBodyAttachmentsAndStreaming() throws Exception {
        String text = "line\n\"example\":".repeat(4096);
        JSONObject reply = item("r","message").put("text",text);
        JSONArray timeline = new JSONArray().put(reply);
        JSONObject turn = new JSONObject().put("id","t").put("status","inProgress").put("timeline",timeline);
        JSONObject thread = new JSONObject().put("id","chat").put("ready",true).put("activeTurnId","t")
            .put("turns",new JSONArray().put(turn));
        ChatRows.Row original = ChatRows.build(thread).get(0);
        assertTrue(original.data.getBoolean("streaming"));
        assertSame(text, original.signature.body());
        assertFalse(original.signature.fields().contains("example"));
        assertEquals(original.signature, ChatRows.build(thread).get(0).signature);
        reply.put("text",text + "!");
        assertNotEquals(original.signature, ChatRows.build(thread).get(0).signature);
        reply.put("text",text).put("files",new JSONArray().put(new JSONObject().put("id","file")));
        assertNotEquals(original.signature, ChatRows.build(thread).get(0).signature);
        reply.remove("files");
        timeline.put(item("next","message"));
        assertNotEquals(original.signature, ChatRows.build(thread).get(0).signature);
        assertEquals(text,original.data.getString("text"));
    }

    @Test public void historyReusesOnlyUnchangedSnapshotsAcrossEditsAndBackfill() throws Exception {
        ChatRows.History history = new ChatRows.History();
        JSONObject old = completed("old"), tail = completed("tail");
        JSONObject chat = new JSONObject().put("id", "chat").put("ready", true)
            .put("turns", new JSONArray().put(old).put(tail));
        List<ChatRows.Row> initial = ChatRows.build(chat, history);
        JSONObject page = new JSONObject().put("id", "chat")
            .put("turns", new JSONArray().put(completed("older")).put(old));
        List<ChatRows.Row> backfilled = ChatRows.build(MobileState.prependHistory(chat, page), history);
        assertEquals("older", backfilled.get(0).data.getString("text"));
        assertSame(initial.get(0), backfilled.get(1));
        assertNotSame(initial.get(1), backfilled.get(2));

        JSONObject state = new JSONObject().put("version", 1).put("threads", new JSONArray().put(chat));
        for (int version = 1; version <= 2; version++) {
            JSONObject edited = completed("old");
            edited.getJSONArray("timeline").getJSONObject(0).put("text", "edited")
                .put("files", new JSONArray().put(new JSONObject().put("id", "image" + version)));
            JSONObject update = new JSONObject().put("id", "chat").put("turns", new JSONArray().put(edited))
                .put("turnOrder", new JSONArray().put("old").put("tail"));
            state = MobileState.merge(state, new JSONObject().put("sync", "delta").put("baseVersion", version)
                .put("version", version + 1).put("threads", new JSONArray().put(update)));
            JSONObject thread = state.getJSONArray("threads").getJSONObject(0);
            ChatRows.Row row = ChatRows.build(thread, history).get(0);
            assertEquals("edited", row.data.getString("text"));
            assertEquals("image" + version, row.data.getJSONArray("files").getJSONObject(0).getString("id"));
            assertEquals(ChatRows.build(thread).get(0).signature, row.signature);
        }
        assertEquals("old", initial.get(0).data.getString("text"));
    }

    @Test public void historyNeverFreezesActivityFailuresOrLastTurnUsage() throws Exception {
        ChatRows.History history = new ChatRows.History();
        JSONObject first = completed("first").put("usage", new JSONObject().put("total", 120).put("calls", 1));
        first.getJSONArray("timeline").put(item("thinking", "reasoningSummary"));
        JSONObject failed = completed("bad").put("failureReason", "failed");
        JSONObject chat = new JSONObject().put("id", "chat").put("ready", true)
            .put("turns", new JSONArray().put(first).put(failed).put(completed("last")));
        List<ChatRows.Row> rows = ChatRows.build(chat, history);
        assertFalse(rows.get(1).data.getBoolean("live"));
        assertEquals("notice", rows.get(3).type);
        chat.put("activeTurnId", "first").put("historyPending", true);
        rows = ChatRows.build(chat, history);
        assertTrue(rows.get(1).data.getBoolean("live"));
        assertTrue(rows.stream().noneMatch(row -> row.type.equals("notice")));
        chat.put("activeTurnId", "").put("historyPending", false);
        assertFalse(ChatRows.build(chat, history).get(1).data.getBoolean("live"));
        chat.put("turns", new JSONArray().put(first));
        assertEquals("turn_usage", ChatRows.build(chat, history).get(2).type);
    }

    @Test public void historyIsBoundedAndReleasedOnChatChangeOrEmptySnapshot() throws Exception {
        ChatRows.History history = new ChatRows.History();
        JSONArray turns = new JSONArray();
        for (int i = 0; i < 52; i++) turns.put(completed("t" + i));
        JSONObject chat = new JSONObject().put("id", "chat").put("turns", turns);
        List<ChatRows.Row> a = ChatRows.build(chat, history), b = ChatRows.build(chat, history);
        assertNotSame(a.get(0), b.get(0));
        assertSame(a.get(1), b.get(1));
        assertNotSame(a.get(51), b.get(51));
        ChatRows.Row other = ChatRows.build(chat.put("id", "other"), history).get(1);
        assertEquals("other:t1:t1", other.key);
        ChatRows.build(new JSONObject().put("id", "other"), history);
        assertNotSame(other, ChatRows.build(chat, history).get(1));
    }

    @Test public void bodyCollapsesEarlierWorkAndLeavesNewThinkingOpen() throws Exception {
        JSONArray timeline = new JSONArray().put(item("first","reasoningSummary"))
            .put(item("cmd","tool").put("exitCode",1)).put(item("latest","reasoningSummary"));
        List<ChatRows.Row> before = rows(timeline);
        ChatRows.Row header = before.get(0);
        assertTrue(ProcessRows.expanded(header, Map.of()));
        assertEquals(1,header.data.getInt("failed"));
        assertFalse(before.get(1).data.getBoolean("defaultOpen"));
        assertTrue(before.get(3).data.getBoolean("defaultOpen"));
        assertEquals(1, ProcessRows.visible(before,Map.of(header.key,false)).size());
        timeline.put(item("empty","message").put("text"," "));
        assertTrue(ProcessRows.expanded(rows(timeline).get(0),Map.of()));
        timeline.put(item("answer","message")).put(item("next","reasoningSummary"));
        List<ChatRows.Row> after = rows(timeline);
        List<ChatRows.Row> visible = ProcessRows.visible(after,Map.of(header.key,true));
        assertEquals(3,visible.size());
        assertEquals("process",visible.get(0).type);
        assertEquals("message",visible.get(1).type);
        assertTrue(visible.get(2).data.getBoolean("defaultOpen"));
        assertEquals(6,ProcessRows.visible(after,Map.of(after.get(0).key,true)).size());
    }

    @Test public void reusedStepRowsRecomputeAChangedBlockWithoutMutatingEarlierResults() throws Exception {
        ChatRows.Row summary = new ChatRows.Row("s","summaries",new JSONObject().put("live",false));
        ChatRows.Row tool = new ChatRows.Row("c","tool",new JSONObject());
        ChatRows.Row failure = new ChatRows.Row("c","tool",new JSONObject().put("exitCode",1));
        ChatRows.Row answer = new ChatRows.Row("r","message",new JSONObject());
        var active = ProcessRows.prepare(List.of(summary,tool));
        var reused = ProcessRows.prepare(List.of(summary,tool));
        assertSame(active.get(0),reused.get(0));
        assertSame(active.get(1),reused.get(1));
        var failed = ProcessRows.prepare(List.of(summary,failure));
        assertEquals(1,failed.get(0).data.getInt("failed"));
        assertEquals(0,active.get(0).data.getInt("failed"));
        var past = ProcessRows.prepare(List.of(summary,tool,failure,answer));
        assertEquals("s:past",past.get(0).key);
        assertEquals(3,past.get(0).data.getInt("count"));
        assertEquals(2,past.get(0).data.getInt("tools"));
        assertEquals("s:past",past.get(1).data.getString("choiceKey"));
        assertEquals("s:current",active.get(1).data.getString("choiceKey"));
        assertTrue(past.get(1).data.getBoolean("defaultOpen"));
        assertFalse(ProcessRows.prepare(List.of(summary,answer)).get(0).data.getBoolean("defaultOpen"));
    }

    @Test public void commandsOnlyHaveAFooterAndNeverHideApprovalOrAnswer() throws Exception {
        JSONArray timeline = new JSONArray();
        for (int i=0;i<8;i++) timeline.put(item("command"+i,"tool"));
        timeline.put(item("reply","message"));
        List<ChatRows.Row> prepared = rows(timeline);
        prepared.add(new ChatRows.Row("approval","approval",new JSONObject()));
        List<ChatRows.Row> collapsed = ProcessRows.visible(prepared,Map.of());
        assertEquals("message",collapsed.get(1).type);
        assertEquals("approval",collapsed.get(collapsed.size()-1).type);
        List<ChatRows.Row> opened = ProcessRows.visible(prepared,Map.of(prepared.get(0).key,true));
        assertEquals("processEnd",opened.get(9).type);
        assertEquals("message",opened.get(10).type);
    }

    @Test public void standaloneThoughtClosesAtVisibleText() throws Exception {
        JSONArray timeline = new JSONArray().put(item("summary","reasoningSummary"));
        assertTrue(rows(timeline).get(0).data.getBoolean("defaultOpen"));
        assertFalse(rows(timeline.put(item("reply","message"))).get(0).data.getBoolean("defaultOpen"));
    }
}
