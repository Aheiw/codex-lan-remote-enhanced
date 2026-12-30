package dev.codexlan.remote;

import static org.junit.Assert.*;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class TranscriptSearchTest {
    @Test public void scrollingCancelsOnlyNavigationAndStreamingCoalescesWhileScanning() {
        TranscriptSearch.Session session = new TranscriptSearch.Session();
        assertFalse(session.rowsChanged());
        session.change("match");
        assertTrue(session.locating());
        assertFalse(session.rowsChanged());
        var scan = session.begin();
        assertTrue(session.rowsChanged());
        for (int i = 0; i < 40; i++) assertFalse(session.rowsChanged());
        session.cancelJump();
        assertTrue(session.accepts(scan));
        assertFalse(session.locating());
        assertTrue(session.refreshPending());
        assertSame(scan, session.begin());
        assertFalse(session.refreshPending());
        assertFalse(session.locating());
    }

    @Test public void editsCloseAndReopenInvalidatePostedCallbacksEvenForSameQuery() {
        TranscriptSearch.Session session = new TranscriptSearch.Session();
        session.change("first");
        var first = session.begin();
        session.change("second");
        var second = session.begin();
        assertFalse(session.accepts(first));
        assertTrue(session.accepts(second));
        session.change("");
        assertFalse(session.accepts(second));
        assertFalse(session.rowsChanged());
        assertFalse(session.refreshPending());
        assertNull(session.begin());
        session.change("second");
        assertFalse(session.accepts(second));
        assertTrue(session.locating());
        assertNotSame(second, session.begin());
    }

    private static ChatRows.Row row(String key, String type, String text) throws Exception {
        return new ChatRows.Row(key, type, new JSONObject().put("text", text));
    }

    private static TranscriptSearch search(String term) {
        var session = new TranscriptSearch.Session();
        session.change(term);
        return session.begin();
    }

    private static final class Counted extends JSONObject {
        int reads;
        @Override public String optString(String key) {
            if ("text".equals(key) || "name".equals(key)) reads++;
            return super.optString(key);
        }
    }

    @Test public void streamingReusesDisplayedBodiesAndFileNamesIncludingMisses() throws Exception {
        Counted body = new Counted(), miss = new Counted(), file = new Counted(), link = new Counted();
        var question = new ChatRows.Row("q", "user", body.put("text", "match me"));
        var answer = new ChatRows.Row("a", "message", miss.put("text", "done")
            .put("files", new JSONArray().put(file.put("name", "other.txt"))));
        var linked = new ChatRows.Row("l", "message", new JSONObject().put("linkFiles",
            new JSONArray().put(link.put("name", "match.txt"))));
        var query = search("match");
        for (int i = 0; i < 33; i++) {
            var tail = row("tail", "message", i % 2 == 0 ? "match " + i : "edited");
            var hits = query.find(List.of(question, answer, linked, tail));
            assertEquals(2 + (i % 2 == 0 ? 1 : 0), hits.size());
            assertEquals(new TranscriptSearch.Hit("q", 0, "提问 · match me"), hits.get(0));
            assertEquals(new TranscriptSearch.Hit("l", 2, "文件 · match.txt"), hits.get(1));
            if (i % 2 == 0) assertEquals("回复 · match " + i, hits.get(2).preview());
        }
        var paged = query.find(List.of(row("p", "user", "match earlier"), question, answer, linked));
        assertEquals(List.of(new TranscriptSearch.Hit("p", 0, "提问 · match earlier"),
            new TranscriptSearch.Hit("q", 1, "提问 · match me"),
            new TranscriptSearch.Hit("l", 3, "文件 · match.txt")), paged);
        for (Counted data : List.of(body, miss, file, link)) assertEquals(1, data.reads);
    }

    @Test public void fileReplacementAndSameKeyRewritesRecheckPrecedenceAndVisibility() throws Exception {
        var query = search("note");
        var original = new ChatRows.Row("a", "message", new JSONObject("{text:'done',files:[{name:'old.txt'}]}"));
        var renamed = new ChatRows.Row("a", "message", new JSONObject("{text:'done',files:[{name:'note.md'}]}"));
        var linked = new ChatRows.Row("a", "message", new JSONObject("{text:'done',linkFiles:[{name:'note.js'}]}"));
        var edited = new ChatRows.Row("a", "message", new JSONObject("{text:'new note',linkFiles:[{name:'note.js'}]}"));
        assertTrue(query.find(List.of(original)).isEmpty());
        assertEquals("文件 · note.md", query.find(List.of(renamed)).get(0).preview());
        assertEquals("文件 · note.js", query.find(List.of(linked)).get(0).preview());
        assertEquals("回复 · new note", query.find(List.of(edited)).get(0).preview());
        assertTrue(query.find(List.of(row("a", "message", "removed"))).isEmpty());
        assertTrue(query.find(List.of(row("a", "approval", "note"))).isEmpty());
    }

    @Test public void mixedHistoryChangesMatchAFreshScanAtEveryPosition() throws Exception {
        var a = row("a", "user", "match a");
        var b = row("b", "message", "miss");
        var c = row("c", "message", "match c");
        var edited = row("b", "message", "match b");
        var earlier = row("before", "message", "match before");
        var tool = row("tool", "tool", "match tool");
        var query = search("match");
        for (var rows : List.of(List.of(a, b, c), List.of(earlier, a, b, c, tool),
                List.of(b, c, a), List.of(c, tool, edited), List.of(edited), List.<ChatRows.Row>of(), List.of(a))) {
            assertEquals(search("match").find(rows), query.find(rows));
        }
    }

    @Test public void changingQueryAndChatDiscardsMatchesAndMissesEvenWithTheSameKeys() throws Exception {
        var session = new TranscriptSearch.Session();
        Counted data = new Counted();
        var rows = List.of(new ChatRows.Row("a", "message", data.put("text", "first")),
            row("b", "message", "second"));
        session.change("first");
        var first = session.begin();
        assertEquals("a", first.find(rows).get(0).key());
        session.change("second");
        var second = session.begin();
        assertEquals(List.of(new TranscriptSearch.Hit("b", 1, "回复 · second")), second.find(rows));
        session.change("");
        session.change("second");
        var reopened = session.begin();
        assertEquals(second.find(rows), reopened.find(rows));
        assertEquals(3, data.reads);
        session.change("");
        session.change("second");
        var other = session.begin();
        var otherRows = List.of(row("a", "message", "second chat"), row("b", "message", "first"));
        assertEquals(List.of(new TranscriptSearch.Hit("a", 0, "回复 · second chat")), other.find(otherRows));
        assertFalse(session.accepts(reopened));
        assertTrue(session.accepts(other));
    }

    @Test public void cancelledWorkerCannotPublishOrSeedTheReplacementQuery() throws Exception {
        var session = new TranscriptSearch.Session();
        session.change("old");
        var old = session.begin();
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        JSONObject blocked = new JSONObject() {
            @Override public String optString(String key) {
                reading.countDown();
                try {
                    if (!resume.await(5, TimeUnit.SECONDS)) throw new AssertionError("scan timed out");
                } catch (InterruptedException cancelled) {
                    Thread.currentThread().interrupt();
                }
                return "old";
            }
        };
        var shared = row("a", "message", "old");
        var rows = List.of(shared, row("c", "message", "new"), new ChatRows.Row("b", "message", blocked));
        var task = new FutureTask<>(() -> old.find(rows));
        var worker = new Thread(task);
        worker.start();
        try {
            assertTrue(reading.await(5, TimeUnit.SECONDS));
            session.change("new");
            var current = session.begin();
            assertTrue(current.find(List.of(shared)).isEmpty());
            worker.interrupt();
            assertTrue(task.get(5, TimeUnit.SECONDS).isEmpty());
            assertFalse(session.accepts(old));
            assertTrue(session.accepts(current));
            resume.countDown();
            assertEquals(List.of(new TranscriptSearch.Hit("c", 1, "回复 · new")), current.find(rows));
        } finally {
            resume.countDown();
            worker.join(5000);
        }
    }

    @Test public void literalCodeAndLocalizedQuestionsMatchOncePerMessage() throws Exception {
        var rows = List.of(row("q", "user", "为什么 List[A] 出错？"),
            row("r", "message", "```java\nList[a] = list[a];\n```"),
            row("x", "approval", "list[a]"), row("y", "question", "list[a]"));
        var hits = search(" list[A] ").find(rows);
        assertEquals(2, hits.size());
        assertEquals("q", hits.get(0).key());
        assertEquals("r", hits.get(1).key());
        assertTrue(hits.get(1).preview().contains("List[a]"));
        assertEquals(1, search("出错").find(rows).size());
        assertTrue(search(".*").find(rows).isEmpty());
        assertNull(search("   "));
    }

    @Test public void searchesOnlyDisplayedTextAndFileNames() throws Exception {
        JSONObject user = new JSONObject().put("text", "<external_codex_apps_open_page>hidden</external_codex_apps_open_page>visible")
            .put("files", new JSONArray("[{name:'notes.txt',path:'hidden'}]"));
        JSONObject assistant = new JSONObject("{text:'done',linkFiles:[{name:'notes.txt'}]}");
        var rows = List.of(new ChatRows.Row("u", "user", user), new ChatRows.Row("a", "message", assistant));
        assertTrue(search("hidden").find(rows).isEmpty());
        assertEquals(1, search("visible").find(rows).size());
        var hits = search("NOTES.TXT").find(rows);
        assertEquals(2, hits.size());
        assertEquals("文件 · notes.txt", hits.get(1).preview());
    }

    @Test public void stableKeysRetainSelectionAfterPaginationAndWrapInBothDirections() throws Exception {
        var a = row("a", "user", "match");
        var b = row("b", "message", "match");
        var c = row("c", "message", "match");
        var query = search("match");
        var first = query.find(List.of(b, c)).get(0);
        var longer = List.of(a, b, c);
        var hits = query.find(longer);
        assertEquals(search("match").find(longer), hits);
        assertEquals(0, first.position());
        assertEquals(1, hits.get(1).position());
        assertEquals(List.of(new TranscriptSearch.Hit("c", 0, "回复 · match")), query.find(List.of(c)));
        assertEquals(1, first.locate(longer));
        assertEquals(-1, first.locate(List.of(c)));
        assertEquals(1, TranscriptSearch.select(hits, first.key(), 2));
        assertEquals(2, TranscriptSearch.select(hits, null, 2));
        assertEquals(2, TranscriptSearch.move(0, hits.size(), -1));
        assertEquals(0, TranscriptSearch.move(2, hits.size(), 1));
        assertEquals(-1, TranscriptSearch.move(-1, 0, 1));
    }

    @Test public void previewBoundsLongLinesWithoutSplittingSurrogatePairs() throws Exception {
        String text = "a".repeat(10) + "\ud840\udc00" + "b".repeat(9) + "needle" + "c".repeat(5000);
        var result = search("needle").find(List.of(row("k", "message", text))).get(0);
        assertTrue(result.preview().contains("\ud840\udc00"));
        assertTrue(result.preview().contains("needle"));
        assertTrue(result.preview().length() < 110);
    }

    @Test public void quotesOnlySelectedLinesAndKeepsExistingDraftBelow() {
        assertEquals("", MessageBody.quoteBlock(" \n "));
        assertEquals("", MessageBody.quoteBlock(null));
        assertEquals("> first\n> second\n> \n> end\n\nfollow up",
            MessageBody.quoteBlock("first\r\nsecond\r\rend") + "follow up");
    }
}
