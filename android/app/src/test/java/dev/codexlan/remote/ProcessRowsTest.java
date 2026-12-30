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

    @Test public void fallbackKeysDistinguishMissingAndExplicitIds() throws Exception {
        JSONArray timeline = new JSONArray();
        for (String type : List.of("user", "reasoningSummary", "tool", "plan", "contextCompaction", "reasoningSummary", "message")) {
            timeline.put(new JSONObject().put("type", type).put("text", type));
        }
        JSONObject missing = new JSONObject().put("status","completed").put("timeline", timeline);
        JSONObject explicit = completed("").put("timeline", new JSONArray()
            .put(item("", "user").put("text", "question")).put(item("a", "message").put("id", 7)));
        JSONObject chat = new JSONObject().put("id", "chat").put("turns", new JSONArray().put(missing).put(explicit));
        var rendered = ChatRows.build(chat, new ChatRows.History());
        assertEquals(List.of("chat:turn-0:item-0", "chat:turn-0:summary-initial", "chat:turn-0:tool:2",
            "chat:turn-0:plan:3", "chat:turn-0:compaction-4", "chat:turn-0:summaries:item-5",
            "chat:turn-0:item-6", "chat::", "chat::7"), rendered.stream().map(row -> row.key).toList());
        assertEquals("", rendered.get(0).data.getString("turnId"));
        assertEquals("", rendered.get(2).data.getString("turnId"));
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

    @Test public void userSignaturesShareRawTextAndTrackEditsFilesAndDelivery() throws Exception {
        String text = "# Files mentioned by the user:\n\n## My request:\n" + "原文\n\"example\"".repeat(4096);
        JSONObject user = item("u", "user").put("text", text);
        JSONObject turn = new JSONObject().put("id", "t").put("timeline", new JSONArray().put(user));
        JSONObject pending = new JSONObject().put("id", "p").put("text", text).put("delivery", "发送中");
        JSONObject queued = new JSONObject().put("id", "q").put("text", text);
        JSONObject thread = new JSONObject().put("id", "chat").put("turns", new JSONArray().put(turn))
            .put("confirmedMessages", new JSONArray().put(pending)).put("queuedMessages", new JSONArray().put(queued));
        String before = thread.toString();
        var original = ChatRows.build(thread);
        assertEquals(before, thread.toString());
        assertEquals(List.of("chat:t:u", "chat:sent:p", "chat:queued:q"), original.stream().map(row -> row.key).toList());
        var repeat = ChatRows.build(thread);
        for (int i = 0; i < original.size(); i++) {
            ChatRows.Row row = original.get(i);
            assertEquals("user", row.type);
            assertSame(text, row.data.getString("text"));
            assertSame(text, row.signature.body());
            assertFalse(row.signature.fields().contains("example"));
            assertEquals(row.signature, repeat.get(i).signature);
        }
        user.put("text", text + "!");
        pending.put("delivery", "发送状态待确认");
        queued.put("files", new JSONArray().put(new JSONObject().put("id", "file")));
        var changed = ChatRows.build(thread);
        for (int i = 0; i < original.size(); i++) assertNotEquals(original.get(i).signature, changed.get(i).signature);
        queued.put("status", "outcome-unknown");
        assertNotEquals(changed.get(2).signature, ChatRows.build(thread).get(2).signature);
    }

    @Test public void userSignaturesDistinguishMissingAndEmptyBodiesAndSupportLegacyInput() throws Exception {
        JSONObject user = new JSONObject().put("type", "user").put("files", new JSONArray().put(new JSONObject()));
        JSONArray timeline = new JSONArray().put(user);
        ChatRows.Row attachment = rows(timeline).get(0);
        assertFalse(attachment.data.has("text"));
        user.put("text", "");
        ChatRows.Row empty = rows(timeline).get(0);
        assertEquals("", empty.data.getString("text"));
        assertNotEquals(attachment.signature, empty.signature);
        String input = "旧版提问\n".repeat(1000);
        JSONObject turn = new JSONObject().put("id", "t").put("input", input);
        ChatRows.Row legacy = ChatRows.build(new JSONObject().put("turns", new JSONArray().put(turn))).get(0);
        assertSame(input, legacy.signature.body());
    }

    @Test public void streamingWhitespaceDoesNotCopyOrChangeTheBody() throws Exception {
        String original = "\n\t  " + "text\n".repeat(2000);
        assertSame(original, ChatRows.displayText(original));
        var answer = item("a", "message").put("text", original);
        var blank = item("b", "message").put("text", " \n\t");
        JSONObject turn = new JSONObject().put("id", "t").put("status", "inProgress")
            .put("timeline", new JSONArray().put(answer).put(blank));
        List<ChatRows.Row> visible = ChatRows.build(new JSONObject().put("id", "chat").put("ready", true)
            .put("activeTurnId", "t").put("turns", new JSONArray().put(turn)));
        assertEquals(1, visible.size());
        assertSame(original, visible.get(0).signature.body());
        assertTrue(visible.get(0).data.getBoolean("streaming"));
        assertEquals("\u5df2\u56de\u590d\uff1aok", ChatRows.displayText("  <send_user_message_question_reply>{\"answer\":\"ok\"}</send_user_message_question_reply>\n"));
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

    @Test public void pagedRowsReuseOnlyCompletedSnapshotsFromTheSameChat() throws Exception {
        ChatRows.History history = new ChatRows.History();
        JSONObject old = completed("old");
        old.getJSONArray("timeline").put(item("summary", "reasoningSummary")).put(item("tool", "tool"));
        JSONArray turns = new JSONArray().put(old);
        for (int i = 1; i < 75; i++) turns.put(completed("t" + i));
        JSONObject chat = new JSONObject().put("id", "chat").put("historyPartial", true)
            .put("ready", true).put("turns", turns);
        var first = ProcessRows.prepare(ChatRows.build(chat, history));
        turns.put(74, completed("latest"));
        var streamed = ProcessRows.prepare(ChatRows.build(chat, history));
        assertSame(first.get(0), streamed.get(0));
        assertSame(first.get(1), streamed.get(1));
        assertEquals("latest", streamed.get(streamed.size() - 1).data.getString("text"));

        chat.put("activeTurnId", "old");
        assertNotSame(first.get(0), ChatRows.build(chat, history).get(0));
        chat.remove("activeTurnId");
        JSONObject edited = completed("old");
        edited.getJSONArray("timeline").getJSONObject(0).put("text", "changed");
        turns.put(0, edited);
        var after = ChatRows.build(chat, history);
        assertEquals(75, after.size());
        assertEquals("changed", after.get(0).data.getString("text"));
        assertSame(after.get(0), ChatRows.build(chat, history).get(0));
        assertEquals("other:old:old", ChatRows.build(chat.put("id", "other"), history).get(0).key);
        chat.put("id", "chat").put("historyPartial", false);
        ChatRows.Row uncached = ChatRows.build(chat, history).get(0);
        assertNotSame(uncached, ChatRows.build(chat, history).get(0));
    }

    @Test public void pagedCacheBoundsTurnsAndRowsWithoutEvictingTheRecentWindow() throws Exception {
        ChatRows.History history = new ChatRows.History();
        JSONArray turns = new JSONArray();
        for (int i = 0; i < 2100; i++) turns.put(completed("t" + i));
        JSONObject chat = new JSONObject().put("id", "chat").put("historyPartial", true).put("turns", turns);
        var first = ChatRows.build(chat, history);
        var next = ChatRows.build(chat, history);
        assertNotSame(first.get(0), next.get(0));
        assertSame(first.get(1), next.get(1));
        assertSame(first.get(2098), next.get(2098));
        assertNotSame(first.get(2099), next.get(2099));

        JSONArray steps = new JSONArray();
        for (int i = 0; i < 4097; i++) steps.put(item("step" + i, "tool"));
        JSONArray wide = new JSONArray().put(completed("a").put("timeline", steps))
            .put(completed("b").put("timeline", steps));
        for (int i = 0; i < 51; i++) wide.put(completed("r" + i));
        first = ChatRows.build(chat.put("turns", wide), history);
        next = ChatRows.build(chat, history);
        assertSame(first.get(0), next.get(0));
        assertNotSame(first.get(4097), next.get(4097));
        assertSame(first.get(8194), next.get(8194));
        assertEquals(first.size(), next.size());
    }

    @Test public void shrinkingAPageRetainsRecentIdentitiesButNeverBringsBackRemovedRows() throws Exception {
        ChatRows.History history = new ChatRows.History();
        JSONArray turns = new JSONArray();
        for (int i = 0; i < 300; i++) turns.put(completed("turn" + i));
        JSONObject chat = new JSONObject().put("id", "chat").put("historyPartial", true).put("turns", turns);
        ChatRows.build(chat, history);
        var full = ChatRows.build(chat, history);
        JSONArray shortPage = new JSONArray().put(turns.get(298)).put(turns.get(299));
        var shortRows = ChatRows.build(chat.put("turns", shortPage), history);
        assertSame(full.get(298), shortRows.get(0));
        var restored = ChatRows.build(chat.put("turns", turns), history);
        assertNotSame(full.get(0), restored.get(0));
        assertSame(shortRows.get(0), restored.get(298));
        ChatRows.build(chat.put("turns", new JSONArray()), history);
        var afterEmpty = ChatRows.build(chat.put("turns", turns), history);
        assertNotSame(restored.get(0), afterEmpty.get(0));
        assertNotSame(restored.get(298), afterEmpty.get(298));
    }

    @Test public void historyDoesNotRecoverEvictedRowsAfterTwoMoreFrames() throws Exception {
        ChatRows.History history = new ChatRows.History();
        JSONObject old = completed("old"), kept = completed("kept"), tail = completed("tail");
        JSONArray all = new JSONArray().put(old).put(kept).put(tail);
        JSONObject chat = new JSONObject().put("id", "chat").put("turns", all);
        List<ChatRows.Row> first = ChatRows.build(chat, history);
        chat.put("turns", new JSONArray().put(kept).put(tail));
        for (int i = 0; i < 2; i++) {
            List<ChatRows.Row> rows = ChatRows.build(chat, history);
            assertEquals(2, rows.size());
            assertSame(first.get(1), rows.get(0));
        }
        List<ChatRows.Row> restored = ChatRows.build(chat.put("turns", all), history);
        assertNotSame(first.get(0), restored.get(0));
        assertSame(first.get(1), restored.get(1));
        assertNotSame(first.get(2), restored.get(2));
    }

    @Test public void historyKeepsEveryRowInOrderAcrossShortAndLongHits() throws Exception {
        ChatRows.History history = new ChatRows.History();
        JSONObject tail = completed("tail");
        JSONArray turns = new JSONArray();
        int[] counts = {0, 1, 2, 3, 4, 5, 100};
        for (int count : counts) {
            JSONArray steps = new JSONArray();
            for (int j = 0; j < count; j++) steps.put(item("step" + j, "tool"));
            turns.put(completed("t" + count).put("timeline", steps));
        }
        JSONObject chat = new JSONObject().put("id", "chat").put("turns", turns.put(tail));
        List<ChatRows.Row> first = ChatRows.build(chat, history);
        JSONArray reversed = new JSONArray();
        for (int i = turns.length() - 2; i >= 0; i--) reversed.put(turns.getJSONObject(i));
        List<ChatRows.Row> next = ChatRows.build(chat.put("turns", reversed.put(tail)), history);
        assertEquals(first.size(), next.size());
        int end = first.size() - 1, start = 0;
        for (int i = counts.length - 1; i >= 0; i--) {
            int count = counts[i];
            assertEquals(first.subList(end - count, end), next.subList(start, start + count));
            end -= count;
            start += count;
        }
        assertEquals(0, end);
        assertNotSame(first.get(start), next.get(start));
    }

    @Test public void sameIdReplacementDoesNotReplayCachedTools() throws Exception {
        ChatRows.History history = new ChatRows.History();
        JSONObject kept = completed("kept"), past = completed("old"), tail = completed("tail");
        for (int j = 0; j < 3; j++) past.getJSONArray("timeline").put(item("cmd" + j, "tool"));
        JSONArray full = new JSONArray().put(kept).put(past).put(tail);
        JSONObject chat = new JSONObject().put("id", "chat").put("turns", full);
        List<ChatRows.Row> first = ChatRows.build(chat, history);
        assertEquals(first.subList(0, 5), ChatRows.build(chat, history).subList(0, 5));
        chat.put("turns", new JSONArray().put(kept).put(completed("old")).put(tail));
        List<ChatRows.Row> edited = ChatRows.build(chat, history);
        assertEquals(3, edited.size());
        assertSame(first.get(0), edited.get(0));
        assertNotSame(first.get(1), edited.get(1));
        assertEquals("tail", edited.get(2).data.getString("text"));
        List<ChatRows.Row> restored = ChatRows.build(chat.put("turns", full), history);
        assertEquals(first.size(), restored.size());
        assertNotSame(first.get(1), restored.get(1));
        assertEquals("cmd2", restored.get(4).data.getString("id"));
    }

    @Test public void interruptedTurnBuildDoesNotLeakRowsAcrossChats() throws Exception {
        ChatRows.History history = new ChatRows.History();
        JSONObject kept = completed("kept"), shared = completed("shared"), tail = completed("tail");
        JSONObject chat = new JSONObject().put("id", "chat").put("turns", new JSONArray().put(kept).put(tail));
        ChatRows.Row first = ChatRows.build(chat, history).get(0);
        ChatRows.build(chat, history);
        JSONObject broken = new JSONObject().put("id", "other")
            .put("turns", new JSONArray().put(shared).put("invalid").put(tail));
        assertThrows(org.json.JSONException.class, () -> ChatRows.build(broken, history));
        assertSame(first, ChatRows.build(chat, history).get(0));
        chat.put("turns", new JSONArray().put(shared).put(kept).put(tail));
        List<ChatRows.Row> recovered = ChatRows.build(chat, history);
        assertEquals("chat:shared:shared", recovered.get(0).key);
        assertSame(first, recovered.get(1));
    }

    @Test public void bodyCollapsesEarlierWorkAndLeavesNewThinkingOpen() throws Exception {
        JSONArray timeline = new JSONArray().put(item("first","reasoningSummary"))
            .put(item("cmd","tool").put("exitCode",1)).put(item("latest","reasoningSummary"));
        List<ChatRows.Row> before = rows(timeline);
        ChatRows.Row header = before.get(0);
        assertTrue(ProcessRows.expanded(header, Map.of()));
        assertEquals(before, ProcessRows.visible(before, Map.of()));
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

    @Test public void cachedHeadTracksSameLengthEditsInTheNextTurn() throws Exception {
        var history = new ChatRows.History();
        var first = completed("first").put("timeline", new JSONArray().put(item("cmd", "tool")));
        var turns = new JSONArray().put(first).put(completed("next"));
        var chat = new JSONObject().put("id", "chat").put("turns", turns);
        var compact = item("fold", "contextCompaction");
        var summary = item("s", "reasoningSummary");
        var tool = item("tail", "tool");
        var failed = item("tail", "tool").put("status", "failed");
        var exited = item("tail", "tool").put("exitCode", -1);
        var edits = List.of(List.of(compact, tool), List.of(summary, tool), List.of(summary, compact),
            List.of(summary, tool), List.of(summary, failed), List.of(summary, exited));
        var versions = new java.util.ArrayList<List<ChatRows.Row>>();
        for (var edit : edits) {
            turns.put(1, completed("next").put("timeline", new JSONArray().put(edit.get(0)).put(edit.get(1))
                .put(item("reply", "message"))));
            var rows = ProcessRows.prepare(ChatRows.build(chat, history));
            versions.add(rows);
            assertSame(versions.get(0).get(1), rows.get(1));
            assertEquals(3, rows.get(0).data.getInt("count"));
            assertEquals("message", rows.get(4).type);
        }
        assertFalse(versions.get(0).get(0).data.getBoolean("thinking"));
        assertTrue(versions.get(1).get(0).data.getBoolean("thinking"));
        assertEquals(1, versions.get(2).get(0).data.getInt("tools"));
        assertEquals(2, versions.get(3).get(0).data.getInt("tools"));
        assertEquals(0, versions.get(3).get(0).data.getInt("failed"));
        assertEquals(1, versions.get(4).get(0).data.getInt("failed"));
        assertSame(versions.get(4).get(0), versions.get(5).get(0));
        assertEquals(-1, versions.get(5).get(3).data.getInt("exitCode"));
    }

    @Test public void summaryRechecksPositionAndChoiceWhenTheHeaderIsReusedOrClosed() throws Exception {
        var first = new ChatRows.Row("first", "summaries", new JSONObject());
        var tool = new ChatRows.Row("cmd", "tool", new JSONObject());
        var compact = new ChatRows.Row("fold", "contextCompaction", new JSONObject());
        var last = new ChatRows.Row("last", "summaries", new JSONObject());
        var queued = new ChatRows.Row("pending", "user", new JSONObject().put("queuedId", "q"));
        var reply = new ChatRows.Row("answer", "message", new JSONObject());
        var initial = ProcessRows.prepare(List.of(first, tool, compact, queued));
        var changed = ProcessRows.prepare(List.of(first, tool, last, queued));
        assertSame(initial.get(0), changed.get(0));
        assertTrue(initial.get(1).data.getBoolean("defaultOpen"));
        assertFalse(changed.get(1).data.getBoolean("defaultOpen"));
        assertTrue(changed.get(3).data.getBoolean("defaultOpen"));
        assertEquals("last:current", changed.get(3).data.getString("choiceKey"));
        var past = ProcessRows.prepare(List.of(first, tool, last, reply, queued));
        assertEquals("first:past", past.get(1).data.getString("choiceKey"));
        assertEquals("last:past", past.get(3).data.getString("choiceKey"));
        assertFalse(past.get(1).data.getBoolean("defaultOpen"));
        assertTrue(past.get(3).data.getBoolean("defaultOpen"));
        assertEquals(List.of(past.get(0), reply, queued), ProcessRows.visible(past, Map.of(changed.get(0).key, true)));
        assertEquals("first:current", changed.get(1).data.getString("choiceKey"));
    }

    @Test public void typedAndPlainHeadersHonorTheSameDefaultsOverridesAndBoundaries() throws Exception {
        var tool = new ChatRows.Row("cmd", "tool", new JSONObject());
        var reply = new ChatRows.Row("reply", "message", new JSONObject());
        for (boolean current : new boolean[]{true, false}) {
            var prepared = ProcessRows.prepare(current ? List.of(tool) : List.of(tool, reply));
            var header = prepared.get(0);
            var plain = new ChatRows.Row(header.key, "process", header.data);
            for (var row : List.of(header, plain)) {
                var rows = List.of(row, tool, reply);
                assertEquals(current, ProcessRows.expanded(row, Map.of()));
                assertEquals(current ? rows : List.of(row, reply), ProcessRows.visible(rows, Map.of()));
                assertEquals(rows, ProcessRows.visible(rows, Map.of(row.key, true)));
                assertEquals(List.of(row, reply), ProcessRows.visible(rows, Map.of(row.key, false)));
            }
        }
    }

    @Test public void rowsWithoutToolsStillFilterQuestionsAndReturnIndependentLists() throws Exception {
        var prompt = new ChatRows.Row("user", "user", new JSONObject());
        var compact = new ChatRows.Row("fold", "contextCompaction", new JSONObject());
        var reply = new ChatRows.Row("answer", "message", new JSONObject());
        var approval = new ChatRows.Row("approval", "approval", new JSONObject());
        var question = new ChatRows.Row("question", "question", new JSONObject());
        var bodies = List.of(prompt, reply);
        var copy = ProcessRows.prepare(bodies);
        assertEquals(bodies, copy);
        copy.clear();
        assertEquals(2, bodies.size());
        assertEquals(List.of(prompt, compact, reply, approval),
            ProcessRows.prepare(List.of(prompt, compact, question, reply, approval)));
        assertTrue(ProcessRows.prepare(List.of(question)).isEmpty());
        var empty = ProcessRows.prepare(List.of());
        empty.add(approval);
        assertEquals(List.of(approval), empty);
    }

    @Test public void separatorsAfterBodyPrefixPreserveApprovalAndIgnoreQueuedMessagesForCollapse() throws Exception {
        var prompt = new ChatRows.Row("u", "user", new JSONObject());
        var reply = new ChatRows.Row("r", "message", new JSONObject());
        var question = new ChatRows.Row("q", "question", new JSONObject());
        var approval = new ChatRows.Row("a", "approval", new JSONObject());
        var compact = new ChatRows.Row("fold", "contextCompaction", new JSONObject());
        var tool = new ChatRows.Row("t", "tool", new JSONObject());
        var queued = new ChatRows.Row("next", "user", new JSONObject().put("queuedId", "pending"));
        var input = List.of(prompt, reply, question, approval, compact, tool, queued);
        var active = ProcessRows.prepare(input);
        assertEquals("fold:current", active.get(3).key);
        assertEquals(List.of(prompt, reply, approval, active.get(3), compact, tool, queued),
            ProcessRows.visible(active, Map.of()));
        var sent = new ChatRows.Row("next", "user", new JSONObject());
        var past = ProcessRows.prepare(List.of(prompt, reply, question, approval, compact, tool, sent));
        assertEquals("fold:past", past.get(3).key);
        assertEquals(List.of(prompt, reply, approval, past.get(3), sent), ProcessRows.visible(past, Map.of()));
        assertEquals("fold:current", active.get(3).key);
    }

    @Test public void laterGroupsCanGrowAfterAStandaloneSummaryAndFilteredQuestion() throws Exception {
        var prompt = new ChatRows.Row("prompt", "user", new JSONObject());
        var summary = new ChatRows.Row("s", "summaries", new JSONObject());
        var question = new ChatRows.Row("q", "question", new JSONObject());
        var first = new ChatRows.Row("a", "tool", new JSONObject());
        var second = new ChatRows.Row("b", "tool", new JSONObject());
        var reply = new ChatRows.Row("r", "message", new JSONObject());
        var approval = new ChatRows.Row("pending", "approval", new JSONObject());
        var result = ProcessRows.prepare(List.of(prompt, summary, question, first, reply, second, approval));
        assertEquals(8, result.size());
        assertSame(prompt, result.get(0));
        assertFalse(result.get(1).data.getBoolean("defaultOpen"));
        assertEquals("a:past", result.get(2).key);
        assertSame(first, result.get(3));
        assertEquals("b:current", result.get(5).key);
        assertEquals(List.of(prompt, result.get(1), result.get(2), reply, result.get(5), second, approval),
            ProcessRows.visible(result, Map.of()));
    }

    @Test public void alternatingSingleToolsAndBodiesKeepEveryHeaderAndTheLastOpenGroup() throws Exception {
        var input = new java.util.ArrayList<ChatRows.Row>();
        for (int i = 0; i < 101; i++) {
            if (i > 0) input.add(new ChatRows.Row("m" + i, "message", new JSONObject()));
            input.add(new ChatRows.Row("t" + i, "tool", new JSONObject()));
        }
        var result = ProcessRows.prepare(input);
        assertEquals(302, result.size());
        for (int i = 0; i < 101; i++) {
            var header = result.get(3 * i);
            assertEquals("t" + i + (i == 100 ? ":current" : ":past"), header.key);
            assertEquals(1, header.data.getInt("count"));
            assertSame(input.get(2 * i), result.get(3 * i + 1));
            if (i < 100) assertSame(input.get(2 * i + 1), result.get(3 * i + 2));
        }
        var visible = ProcessRows.visible(result, Map.of());
        assertEquals(202, visible.size());
        assertSame(input.get(200), visible.get(201));
    }

    @Test public void togglingCachedStepsPreservesOrderAndFooterBoundary() throws Exception {
        for (int count = 1; count <= 5; count++) {
            JSONArray steps = new JSONArray();
            for (int i = 0; i < count; i++) steps.put(item("cmd" + i, "tool"));
            JSONObject past = completed("past").put("timeline", steps);
            JSONObject chat = new JSONObject().put("id", "chat")
                .put("turns", new JSONArray().put(past).put(completed("tail")));
            ChatRows.History history = new ChatRows.History();
            var prepared = ProcessRows.prepare(ChatRows.build(chat, history));
            ChatRows.Row header = prepared.get(0), tail = prepared.get(count + 1);
            assertEquals(List.of(header, tail), ProcessRows.visible(prepared, Map.of()));

            var opened = ProcessRows.visible(prepared, Map.of(header.key, true));
            int end = count + 1;
            assertEquals(prepared.subList(0, end), opened.subList(0, end));
            if (count == 5) {
                assertEquals("processEnd", opened.get(end).type);
                assertEquals(header.key + ":end", opened.get(end).key);
                end++;
            }
            assertEquals(List.of(tail), opened.subList(end, opened.size()));

            var rebuilt = ProcessRows.prepare(ChatRows.build(chat, history));
            assertEquals(opened.subList(0, count + 1), rebuilt.subList(0, count + 1));
            assertEquals(List.of(header, rebuilt.get(count + 1)), ProcessRows.visible(rebuilt, Map.of(header.key, false)));
        }
    }

    @Test public void footerSharesSerializedFieldsButKeepsItsOwnKeyAndType() throws Exception {
        JSONArray steps = new JSONArray();
        for (int i = 0; i < 5; i++) steps.put(item("cmd" + i, "tool"));
        var prepared = rows(steps);
        ChatRows.Row header = prepared.get(0);
        ChatRows.Row footer = ProcessRows.visible(prepared, Map.of()).get(6);
        assertEquals(header.key + ":end", footer.key);
        assertSame(header.data, footer.data);
        assertEquals(new ChatRows.Signature("processEnd", header.data.toString(), null), footer.signature);
        assertNotEquals(header.signature, footer.signature);
        assertSame(header.signature.fields(), footer.signature.fields());
    }

    @Test public void footerTracksChangedFailureAndCurrentStateWithoutChangingOldRows() throws Exception {
        var first = new ChatRows.Row("first", "summaries", new JSONObject());
        var tool = new ChatRows.Row("cmd", "tool", new JSONObject());
        var failed = new ChatRows.Row("cmd", "tool", new JSONObject().put("exitCode", 1));
        var reply = new ChatRows.Row("reply", "message", new JSONObject());
        var active = ProcessRows.prepare(List.of(first, tool, tool, tool, tool));
        var original = ProcessRows.visible(active, Map.of()).get(6);
        var changed = ProcessRows.prepare(List.of(first, tool, tool, tool, failed));
        var updated = ProcessRows.visible(changed, Map.of()).get(6);
        assertEquals(original.key, updated.key);
        assertNotEquals(original.signature, updated.signature);
        assertEquals(1, updated.data.getInt("failed"));
        var past = ProcessRows.prepare(List.of(first, tool, tool, tool, failed, reply));
        assertEquals(List.of(past.get(0), reply), ProcessRows.visible(past, Map.of()));
        var reopened = ProcessRows.visible(past, Map.of(past.get(0).key, true));
        assertEquals("first:past:end", reopened.get(6).key);
        assertFalse(reopened.get(6).data.getBoolean("current"));
        assertEquals(new ChatRows.Signature("processEnd", past.get(0).data.toString(), null), reopened.get(6).signature);
        assertSame(reply, reopened.get(7));
        assertTrue(original.data.getBoolean("current"));
        assertEquals(0, original.data.getInt("failed"));
        assertEquals(original.signature, ProcessRows.visible(active, Map.of()).get(6).signature);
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
