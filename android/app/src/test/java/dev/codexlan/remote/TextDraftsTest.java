package dev.codexlan.remote;

import static org.junit.Assert.*;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.concurrent.Executor;
import org.json.JSONObject;
import org.junit.Test;

public class TextDraftsTest {
    private static final class Queue extends ArrayDeque<Runnable> implements Executor {
        public void execute(Runnable action) { add(action); }
        void drain() { while (!isEmpty()) remove().run(); }
    }

    private static final class Editor implements CharSequence {
        final StringBuilder text = new StringBuilder();
        int snapshots;
        public int length() { return text.length(); }
        public char charAt(int index) { return text.charAt(index); }
        public CharSequence subSequence(int start, int end) { throw new AssertionError("copied a draft range"); }
        @Override public String toString() {
            snapshots++;
            return text.toString();
        }
    }

    private static final class Memory implements TextDrafts.Store {
        String json = "{}";
        int writes;
        boolean failRead, failWrite;
        public JSONObject read() throws Exception {
            if (failRead) throw new IOException();
            return new JSONObject(json);
        }
        public void write(JSONObject values) throws Exception {
            if (failWrite) throw new IOException();
            json = values.toString();
            writes++;
        }
    }

    private final Queue io = new Queue(), ui = new Queue();
    private final Memory store = new Memory();
    private int failures, displays;

    private TextDrafts open(String pc, Memory file) {
        return new TextDrafts(pc, file, io, ui, () -> displays++, () -> failures++);
    }

    private void finish() {
        io.drain();
        ui.drain();
    }

    @Test public void partialCommitsFreezeOnceBeforeIoAndKeepLaterTypingSeparate() throws Exception {
        TextDrafts drafts = open("pc", store);
        finish();
        Editor editor = new Editor();
        String body = "长文测试".repeat(30000);
        for (int start = 0; start < body.length(); start += 257) {
            editor.text.append(body, start, Math.min(start + 257, body.length()));
            drafts.put("a", editor);
        }
        assertEquals("", drafts.get("b"));
        assertFalse(drafts.confirmed("b", body));
        assertEquals(0, editor.snapshots);
        assertTrue(io.isEmpty());

        drafts.flush();
        assertEquals(1, editor.snapshots);
        editor.text.append("续写");
        drafts.put("a", editor);
        finish();
        assertEquals(body, store.read().getString("a"));
        assertEquals(1, editor.snapshots);
        drafts.flush();
        drafts.flush();
        finish();
        assertEquals(body + "续写", store.read().getString("a"));
        assertEquals(2, editor.snapshots);
        assertEquals(2, store.writes);
    }

    @Test public void convertingPastedTextBackToSavedPromptSkipsIntermediateWrites() {
        store.json = "{a:'提示'}";
        TextDrafts drafts = open("pc", store);
        finish();
        Editor editor = new Editor();
        editor.text.append("提示").append("正文".repeat(2000));
        drafts.put("a", editor);
        editor.text.setLength(2);
        drafts.put("a", editor);
        drafts.flush();
        finish();
        assertEquals("提示", drafts.get("a"));
        assertEquals(1, editor.snapshots);
        assertEquals(0, store.writes);
    }

    @Test public void sendingSharesThePendingSnapshotWithAutosaveAndConfirmation() throws Exception {
        TextDrafts drafts = open("pc", store);
        finish();
        Editor editor = new Editor();
        editor.text.append(" \n").append("正文".repeat(60000)).append('\t');
        drafts.put("a", editor);
        String sent = drafts.snapshotForSend("a", editor);
        assertEquals(editor.text.toString(), sent);
        assertTrue(io.isEmpty());
        drafts.flush();
        finish();
        assertEquals(sent, store.read().getString("a"));
        assertTrue(drafts.confirmed("a", sent));
        finish();
        assertFalse(store.read().has("a"));
        assertEquals(1, editor.snapshots);
    }

    @Test public void attachmentConfirmationComparesTheRawDraftAndKeepsNewTyping() throws Exception {
        TextDrafts drafts = open("pc", store);
        finish();
        Editor editor = new Editor();
        editor.text.append(" \t\n");
        drafts.put("a", editor);
        String sent = drafts.snapshotForSend("a", editor);
        assertEquals(" \t\n", sent);
        assertFalse(drafts.confirmed("a", "请查看附件。"));
        editor.text.append("补充");
        drafts.put("a", editor);
        assertFalse(drafts.confirmed("a", sent));
        drafts.flush();
        finish();
        assertEquals(sent + "补充", store.read().getString("a"));
        assertEquals(2, editor.snapshots);
    }

    @Test public void sendingUsesTheVisibleInputWithoutFreezingAnotherEditor() {
        TextDrafts drafts = open("pc", store);
        finish();
        Editor editor = new Editor();
        editor.text.append("pending");
        drafts.put("a", editor);
        assertEquals("visible", drafts.snapshotForSend("a", new StringBuilder("visible")));
        assertEquals("other", drafts.snapshotForSend("b", "other"));
        assertEquals(0, editor.snapshots);
        assertEquals("pending", drafts.get("a"));
    }

    @Test public void switchingEditorsFreezesPreviousChatBeforeLateConfirmation() throws Exception {
        TextDrafts drafts = open("pc", store);
        StringBuilder first = new StringBuilder("sent");
        StringBuilder second = new StringBuilder("sent");
        drafts.put("a", first);
        drafts.put("b", second);
        first.setLength(0);
        assertTrue(drafts.confirmed("a", "sent"));
        second.append(" again");
        drafts.put("b", second);
        assertFalse(drafts.confirmed("b", "sent"));
        finish();
        assertFalse(store.read().has("a"));
        assertEquals("sent", store.read().getString("b"));
        drafts.flush();
        finish();
        assertEquals("sent again", store.read().getString("b"));
    }

    @Test public void delayedRestoreReadsCurrentEditorAndPreservesAnExplicitClear() throws Exception {
        store.json = "{a:'old',b:'keep'}";
        TextDrafts drafts = open("pc", store);
        io.drain();
        StringBuilder editor = new StringBuilder("new");
        drafts.put("a", editor);
        ui.drain();
        assertEquals("new", drafts.get("a"));
        editor.setLength(0);
        drafts.put("a", editor);
        drafts.flush();
        finish();
        assertFalse(store.read().has("a"));
        assertEquals("keep", store.read().getString("b"));
    }

    @Test public void lateQueueRecallWritesOnlyTheOriginalDraftWhileAnotherEditorIsLive() throws Exception {
        store.json = "{a:'原稿',b:'之前'}";
        TextDrafts drafts = open("pc", store);
        finish();
        assertTrue(drafts.canRecall("a"));
        drafts.put("a", "  新输入\n");
        drafts.flush();
        Editor other = new Editor();
        other.text.append("正在编辑");
        drafts.put("b", other);
        String recalled = "正文\n".repeat(40000);
        assertTrue(drafts.recall("a", recalled));
        finish();
        assertEquals(recalled + "\n  新输入\n", store.read().getString("a"));
        assertEquals("之前", store.read().getString("b"));
        assertEquals(0, other.snapshots);
        drafts.flush();
        finish();
        assertEquals("正在编辑", store.read().getString("b"));
    }

    @Test public void queueRecallWaitsForTheOriginalDraftAndRetriesTheMergedText() throws Exception {
        store.json = "{a:'old'}";
        TextDrafts drafts = open("pc", store);
        io.drain();
        assertFalse(drafts.canRecall("a"));
        assertFalse(drafts.recall("a", "early"));
        ui.drain();
        assertEquals("old", drafts.get("a"));
        assertTrue(drafts.canRecall("a"));
        StringBuilder editor = new StringBuilder("latest");
        drafts.put("a", editor);
        store.failWrite = true;
        assertTrue(drafts.recall("a", "queued"));
        editor.setLength(0);
        finish();
        assertEquals(1, failures);
        assertEquals("queued\nlatest", drafts.get("a"));
        store.failWrite = false;
        drafts.retry();
        finish();
        assertEquals("queued\nlatest", store.read().getString("a"));
    }

    @Test public void queueRecallDistinguishesClearedTextFromRemovedChatAndClosedPairing() throws Exception {
        TextDrafts drafts = open("pc", store);
        finish();
        drafts.put("a", "sent");
        assertTrue(drafts.confirmed("a", "sent"));
        assertTrue(drafts.recall("a", "next"));
        drafts.put("b", "  \n\t");
        assertTrue(drafts.recall("b", "  queued  "));
        assertFalse(drafts.recall("b", ""));
        drafts.remove("a");
        assertFalse(drafts.recall("a", "late"));
        finish();
        assertFalse(store.read().has("a"));
        assertEquals("  queued  ", store.read().getString("b"));
        drafts.close(true);
        assertFalse(drafts.recall("b", "late"));
        finish();
        assertEquals(0, store.read().length());
    }

    @Test public void malformedValuesAndUnboundChatNeverPopulateTheComposer() {
        store.json = "{'':'unknown',a:42,b:null,c:'text'}";
        TextDrafts drafts = open("pc", store);
        finish();
        assertEquals("", drafts.get(""));
        assertEquals("", drafts.get("a"));
        assertEquals("", drafts.get("b"));
        assertEquals("text", drafts.get("c"));
    }

    @Test public void delayedRestoreCannotReplaceTypingOrResurrectDeletedText() throws Exception {
        store.json = "{a:'old',b:'delete',c:'keep'}";
        TextDrafts drafts = open("pc", store);
        io.drain();
        drafts.put("a", "new");
        drafts.remove("b");
        finish();
        assertEquals("new", drafts.get("a"));
        assertEquals("", drafts.get("b"));
        assertEquals("keep", drafts.get("c"));
        assertFalse(store.read().has("b"));
        assertEquals(1, displays);
    }

    @Test public void recreationReadsLastEditAfterQueuedCloseWithoutBundlingBody() {
        TextDrafts first = open("pc", store);
        first.put("", "no selection");
        first.put("chat", "first");
        StringBuilder editor = new StringBuilder("  second\nline  ");
        first.put("chat", editor);
        first.close(false);
        editor.setLength(0);
        TextDrafts second = open("pc", store);
        finish();
        assertEquals(1, store.writes);
        assertEquals(1, displays);
        assertEquals("  second\nline  ", second.get("chat"));
        assertEquals("", second.get(""));
        second.flush();
        finish();
        assertEquals(1, store.writes);
    }

    @Test public void confirmationOnlyClearsMatchingChatAndExactText() throws Exception {
        TextDrafts drafts = open("pc", store);
        drafts.put("a", "sent");
        drafts.put("b", "sent");
        drafts.flush();
        drafts.put("b", "sent ");
        assertFalse(drafts.confirmed("b", "sent"));
        assertTrue(drafts.confirmed("a", "sent"));
        finish();
        assertFalse(store.read().has("a"));
        assertEquals("sent ", store.read().getString("b"));
        assertTrue(drafts.confirmed("b", "sent "));
        finish();
        assertEquals(0, store.read().length());
    }

    @Test public void failedWriteRetriesCurrentTextEvenWhenFailureArrivesLate() throws Exception {
        TextDrafts drafts = open("pc", store);
        store.failWrite = true;
        drafts.put("a", "old");
        drafts.put("b", "retry");
        drafts.flush();
        io.drain();
        StringBuilder editor = new StringBuilder("new");
        drafts.put("a", editor);
        store.failWrite = false;
        ui.drain();
        assertEquals(1, failures);
        drafts.retry();
        editor.setLength(0);
        finish();
        assertEquals("new", store.read().getString("a"));
        assertEquals("retry", store.read().getString("b"));
    }

    @Test public void unreadableStoreIsNotOverwrittenAndRetriesMergeOtherChats() throws Exception {
        store.json = "{a:'old',b:'keep'}";
        store.failRead = true;
        TextDrafts drafts = open("pc", store);
        drafts.put("a", "typed");
        drafts.flush();
        finish();
        assertEquals(0, store.writes);
        store.failRead = false;
        drafts.retry();
        finish();
        assertEquals("keep", drafts.get("b"));
        assertEquals("typed", store.read().getString("a"));
        assertEquals("keep", store.read().getString("b"));
    }

    @Test public void foregroundRetriesConfirmedDeletionWithoutAnotherEdit() throws Exception {
        store.json = "{a:'sent',b:'keep'}";
        TextDrafts drafts = open("pc", store);
        finish();
        store.failWrite = true;
        assertTrue(drafts.confirmed("a", "sent"));
        finish();
        assertEquals(1, failures);
        assertEquals("", drafts.get("a"));
        store.failWrite = false;
        drafts.retry();
        finish();
        assertFalse(store.read().has("a"));
        assertEquals("keep", store.read().getString("b"));
        drafts.retry();
        finish();
        assertEquals(1, store.writes);
    }

    @Test public void clearPairingOrdersEraseAfterWritesAndIgnoresOldCallbacks() throws Exception {
        store.json = "{same:'first'}";
        Memory other = new Memory();
        other.json = "{same:'other'}";
        TextDrafts first = open("one", store);
        first.put("same", "late");
        first.flush();
        io.drain();
        Editor editor = new Editor();
        editor.text.append("unsaved");
        first.put("same", editor);
        first.close(true);
        first.put("same", "stale input");
        assertFalse(first.confirmed("same", "late"));
        assertEquals("", first.get("same"));
        TextDrafts second = open("two", other);
        finish();
        assertEquals(0, editor.snapshots);
        assertEquals(1, displays);
        assertEquals("other", second.get("same"));
        assertEquals(0, store.read().length());
        assertEquals(0, other.writes);
    }
}
