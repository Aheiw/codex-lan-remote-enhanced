package dev.codexlan.remote;

import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import static dev.codexlan.remote.TaskPanel.fields;
import static org.junit.Assert.*;

public class FileChangesTest {
    private static JSONObject edit(String id, JSONObject... files) {
        JSONArray rows = new JSONArray();
        for (JSONObject file : files) rows.put(file);
        return fields("id", id, "type", "tool", "toolType", "fileChange", "status", "completed",
            "files", rows, "changeCount", files.length);
    }

    private static JSONObject turn(String id, String prompt, JSONObject... items) {
        JSONArray timeline = new JSONArray();
        if (!prompt.isEmpty()) timeline.put(fields("id", "u", "type", "user", "text", prompt));
        for (JSONObject item : items) timeline.put(item);
        return fields("id", id, "status", "completed", "timeline", timeline);
    }

    private static List<ChatRows.Row> source(String chat, JSONObject... turns) throws Exception {
        JSONArray array = new JSONArray();
        for (JSONObject turn : turns) array.put(turn);
        var source = new FileChanges.Source();
        var rows = ChatRows.build(fields("id", chat, "turns", array));
        for (var row : ProcessRows.prepare(rows)) source.accept(row);
        return source.records();
    }

    @Test public void groupsNewestTurnFirstAndKeepsRepeatedFileEditsInOperationOrder() throws Exception {
        JSONObject a = fields("name", "a.js", "path", "src/a.js", "added", 2, "removed", 1, "diff", "-a\n+b\n+c");
        JSONObject b = fields("name", "a.js", "path", "test/a.js", "added", 1, "removed", 0, "diff", "+d");
        JSONObject c = fields("name", "a.js", "path", "src/a.js", "added", 0, "removed", 1, "diff", "-b");
        var rows = source("chat", turn("t1", "First", edit("one", a, b), edit("two", c)),
            turn("t2", "Second", edit("three", b)));
        var groups = FileChanges.collect(rows);
        assertEquals(2, groups.size());
        assertEquals("Second", groups.get(0).title());
        assertEquals("t1", groups.get(1).id());
        assertEquals("First", groups.get(1).title());
        var files = groups.get(1).edits();
        assertEquals(3, files.size());
        assertEquals("src/a.js", files.get(0).path());
        assertEquals("+2  -1", files.get(0).lines());
        assertEquals("test/a.js", files.get(1).path());
        assertEquals("-b", files.get(2).diff());
        assertEquals("+0  -1", files.get(2).lines());
        assertFalse(files.get(2).partial());
    }

    @Test public void noChangesAreInferredFromCommandsFailuresApprovalsOrUnfinishedEdits() throws Exception {
        JSONObject file = fields("name", "ignored", "diff", "+test");
        for (String status : List.of("inProgress", "failed", "declined", "interrupted", "")) {
            assertTrue(source("chat", turn("t", "prompt", edit("e", file).put("status", status))).isEmpty());
        }
        assertTrue(source("chat", turn("t", "prompt",
            edit("cmd", file).put("toolType", "commandExecution"),
            edit("approval", file).put("type", "approval"),
            fields("id", "a", "type", "message", "text", "fileChange", "files", new JSONArray().put(file)))).isEmpty());
        assertTrue(source("chat", turn("", "prompt", edit("e", file))).isEmpty());
    }

    @Test public void clippedDiffAndUnprojectedFilesStayPartialWithoutGuessingCountsOrPaths() throws Exception {
        JSONObject file = fields("name", "a", "diff", "@@ ...", "added", 3000, "removed", 2);
        JSONObject unknown = fields("name", "b", "added", 0, "removed", 0);
        JSONObject malformed = fields("name", "c", "diff", JSONObject.NULL, "added", "3", "removed", -1);
        JSONObject tool = edit("e", file, unknown, malformed).put("truncated", true)
            .put("changeCount", 5).put("input", "not-a-file-reference");
        var groups = FileChanges.collect(source("a", turn("t", "", tool)));
        assertEquals("轮次 t", groups.get(0).title());
        var edits = groups.get(0).edits();
        assertEquals(4, edits.size());
        assertEquals("+3000  -2", edits.get(0).lines());
        assertEquals("@@ ...", edits.get(0).diff());
        assertTrue(edits.get(0).partial());
        assertEquals("", edits.get(1).lines());
        assertEquals("", edits.get(2).lines());
        assertEquals("", edits.get(2).diff());
        assertEquals("2 项未返回文件详情", edits.get(3).name());
        assertFalse(edits.toString().contains("not-a-file-reference"));
    }

    @Test public void editsInvalidateOnDiffPromptOrderOrChatButNotReplyStreaming() throws Exception {
        JSONObject file = fields("name", "a", "diff", "+a");
        JSONObject message = fields("id", "response", "type", "message", "text", "one");
        JSONObject turn = turn("t", "question", edit("e", file), message);
        var initial = source("chat", turn);
        message.put("text", "two");
        assertTrue(FileChanges.same(initial, source("chat", turn)));
        assertFalse(FileChanges.same(initial, source("other", turn)));
        assertFalse(FileChanges.same(initial, source("chat", turn("t", "changed", edit("e", file)))));
        assertFalse(FileChanges.same(initial, source("chat", turn("t", "question", edit("e", file), edit("e2", file)))));
        var changed = source("chat", turn("t", "question", edit("e", fields("name", "a", "diff", "+b"))));
        assertFalse(FileChanges.same(initial, changed));
        assertEquals("+a", FileChanges.collect(initial).get(0).edits().get(0).diff());
        assertTrue(FileChanges.collect(source("other")).isEmpty());
    }

    @Test public void detailsSurvivePagingButNotReplacedToolsDiffsOrRemovedRows() throws Exception {
        JSONObject file = fields("name", "a.js", "path", "src/a.js", "diff", "+x");
        JSONObject latest = turn("t2", "Second", edit("op", file));
        FileChangeList list = new FileChangeList(null);
        list.update(source("chat", latest));
        assertEquals(2, list.getCount());
        assertFalse(list.isEnabled(0));
        assertTrue(list.isEnabled(1));
        FileChanges.Edit shown = (FileChanges.Edit) list.getItem(1);
        list.update(source("chat", turn("t1", "First", edit("op", file)), latest));
        assertTrue(list.contains(shown));
        list.update(source("chat", turn("t1", "First", edit("op", file))));
        assertFalse(list.contains(shown));
        list.update(source("chat", turn("t2", "Second", edit("replacement", file))));
        assertFalse(list.contains(shown));
        list.update(source("chat", turn("t2", "Second", edit("op", file.put("diff", "+y")))));
        assertFalse(list.contains(shown));
        list.update(List.of());
        assertEquals(0, list.getCount());
        assertNull(list.getItem(-1));
        assertFalse(list.isEnabled(1));
    }

    @Test public void missingDiffIsNotAnEmptyPatchAndClippingIsExplicit() throws Exception {
        JSONObject file = fields("path", "src/a.js", "added", 0, "removed", 0);
        FileChangeList list = new FileChangeList(null);
        list.update(source("chat", turn("t", "", edit("a", file),
            edit("b", file, fields("path", "b", "diff", "+x", "added", 1, "removed", 0)).put("truncated", true),
            edit("c").put("changeCount", 2))));
        assertEquals("行数未知 · 未返回差异", ((FileChanges.Edit) list.getItem(1)).summary());
        assertEquals("行数未知 · 记录已截断，未返回差异", ((FileChanges.Edit) list.getItem(2)).summary());
        assertEquals("+1  -0 · 记录已截断", ((FileChanges.Edit) list.getItem(3)).summary());
        assertEquals("2 项未返回文件详情", ((FileChanges.Edit) list.getItem(4)).name());
        for (int i = 0; i < list.getCount(); i++) assertEquals(i == 3, list.isEnabled(i));
    }

    @Test public void catalogRevocationAndArchiveHideOfflineEditsEvenWithCachedThread() throws Exception {
        FileChanges.Access access = new FileChanges.Access();
        JSONArray threads = new JSONArray().put(fields("id", "a"));
        JSONObject state = fields("computer", "pc", "online", false, "threads", threads);
        assertTrue(access.allows(state, "pc", "a", false));
        state.put("catalog", threads);
        assertTrue(access.allows(state, "pc", "a", false));
        assertFalse(access.allows(state, "pc", "a", true));
        assertFalse(access.allows(state, "other", "a", false));
        assertFalse(access.allows(state, "pc", "b", false));
        state.put("catalog", new JSONArray().put(fields("id", "b")));
        assertFalse(access.allows(state, "pc", "a", false));
        state.put("catalog", new JSONArray()).put("catalogAuthoritative", true);
        assertFalse(access.allows(state, "pc", "a", false));
        state.put("catalog", threads);
        assertTrue(access.allows(state, "pc", "a", false));
    }
}
