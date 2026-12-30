package dev.codexlan.remote;

import dev.codexlan.remote.ComposeAttachments.Item;
import java.io.File;
import java.io.InterruptedIOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class PastedTextTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    @Test public void ordinaryAndBlankPastesStayInTheEditor() {
        List<String> received = new ArrayList<>();
        assertFalse(PastedText.offer(null, received::add));
        assertFalse(PastedText.offer("", received::add));
        assertFalse(PastedText.offer(" \t\r\n\u3000\u00a0".repeat(500), received::add));
        assertFalse(PastedText.offer("a".repeat(1999), received::add));
        assertFalse(PastedText.offer("\ud840\udc00".repeat(1999), received::add));
        assertTrue(received.isEmpty());
    }

    @Test public void thresholdCountsCodePointsAndOffersOneImmutableSnapshot() {
        List<String> received = new ArrayList<>();
        String text = "\ud840\udc00".repeat(1999) + "甲";
        StringBuilder clipboard = new StringBuilder(text);
        assertTrue(PastedText.offer(clipboard, received::add));
        clipboard.setLength(0);
        assertEquals(List.of(text), received);
        assertTrue(PastedText.offer(" ".repeat(5000) + "z", received::add));
        assertEquals(2, received.size());
    }

    @Test public void imeRequiresAnExactReadableClipboardMatchAndNeverProbesOrdinaryInput() {
        String text = "长文\ud840\udc00\r\n".repeat(6000) + "尾部  ";
        List<String> received = new ArrayList<>();
        for (String ordinary : List.of("a", " \t".repeat(3000), "\ud840\udc00".repeat(1999))) {
            assertFalse(PastedText.offerIme(ordinary, () -> { throw new AssertionError("clipboard read"); }, received::add));
        }
        assertFalse(PastedText.offerIme(text, () -> null, received::add));
        assertFalse(PastedText.offerIme(text, () -> text.trim(), received::add));
        assertFalse(PastedText.offerIme(text, () -> text.substring(0, text.length()-1) + "x", received::add));
        assertFalse(PastedText.offerIme(text, () -> text, value -> false));
        assertTrue(received.isEmpty());
        assertTrue(PastedText.offerIme(new StringBuilder(text), () -> new StringBuilder(text), received::add));
        assertEquals(List.of(text), received);
    }

    @Test public void imeUsesOriginalLineEndingsAndCountsTheOriginalCodePoints() throws Exception {
        String clip = "𠀀".repeat(1998) + "\r\n";
        String normalized = clip.replace("\r\n", "\n");
        List<String> received = new ArrayList<>();
        assertTrue(PastedText.offerIme(normalized, () -> clip, received::add));
        assertEquals(List.of(clip), received);
        File saved = folder.newFile();
        PastedText.write(saved, received.get(0), () -> false);
        assertArrayEquals(clip.getBytes(StandardCharsets.UTF_8), Files.readAllBytes(saved.toPath()));
        assertFalse(PastedText.offerIme(normalized, () -> normalized, received::add));
        assertFalse(PastedText.offerIme(normalized, () -> clip.stripTrailing() + "\r", received::add));
        assertFalse(PastedText.offerIme(normalized, () -> clip + " ", received::add));
        assertEquals(1, received.size());
    }

    @Test public void segmentedImeRestoresReversedSelectionAfterAnExactMatch() {
        String clip = "段落𠀀\r\n".repeat(900);
        String text = clip.replace("\r\n", "\n");
        StringBuilder draft = new StringBuilder("前原文后");
        var run = new PastedText.ImeRun(draft, 3, 1);
        draft.delete(1, 3);
        int checks = 0;
        long now = 100;
        for (int i = 0; i < text.length(); i += 257) {
            int end = Math.min(i + 257, text.length());
            if (i > 0) assertTrue(run.continuesAt(i + 1, i + 1, now));
            draft.insert(i + 1, text, i, end);
            run.advance(draft, end + 1, now);
            now += 350;
            if (run.waiting() || !PastedText.possibleIme(draft, run.start(), end + 1)) continue;
            checks++;
            run = run.matchingRun(draft, clip);
            assertNotNull(run);
            assertEquals(end == text.length(), run.complete());
        }
        assertEquals(2, checks);
        assertTrue(run.complete());
        assertEquals(3, run.anchor);
        assertEquals(1, run.cursor);
        assertEquals("前原文后", draft.replace(run.start(), text.length() + 1, run.replaced).toString());
    }

    @Test public void segmentedImeDoesNotCaptureThePromptOrStartInsideACommit() {
        String clip = "文".repeat(2600);
        String draft = "请概括" + clip;
        var run = new PastedText.ImeRun("", 0, 0);
        run.advance(draft, 3, 100);
        run.advance(draft, 2100, 150);
        run = run.matchingRun(draft, clip);
        assertEquals(3, run.start());
        assertEquals(3, run.cursor);
        assertEquals("", run.replaced);
        run.advance(draft, draft.length(), 200);
        assertTrue(run.matchingRun(draft, clip).complete());

        var unrelated = new PastedText.ImeRun("", 0, 0);
        unrelated.advance(draft, 2, 100);
        unrelated.advance(draft, draft.length(), 150);
        assertNull(unrelated.matchingRun(draft, clip));
    }

    @Test public void segmentedPasteCanShareItsFirstLineWithThePrompt() {
        String line = "段落内容与换行\n";
        String text = line.repeat(336) + "段落末尾及空格";
        for (String prompt : List.of("", "请整理")) {
            String draft = prompt + line + text;
            int pasteStart = prompt.length() + line.length();
            var run = new PastedText.ImeRun("", 0, 0);
            if (!prompt.isEmpty()) run.advance(draft, prompt.length(), 10);
            run.advance(draft, pasteStart, 20);
            run.advance(draft, pasteStart + 1024, 30);
            run.advance(draft, pasteStart + 2048, 40);
            run = run.matchingRun(draft, text);
            assertTrue(run.waiting());
            run.advance(draft, draft.length(), 50);
            run = run.matchingRun(draft, text);
            assertNotNull(run);
            assertTrue(run.complete());
            assertEquals(pasteStart, run.start());
            assertEquals(prompt + line, draft.substring(0, run.start()));
        }
    }

    @Test public void repeatedPrefixInsideOneCommitIsNeverASecondPasteStart() {
        String text = "文".repeat(2694) + "尾";
        String draft = "文" + text;
        var run = new PastedText.ImeRun("", 0, 0);
        run.advance(draft, 2049, 10);
        run = run.matchingRun(draft, text);
        assertTrue(run.waiting());
        run.advance(draft, draft.length(), 20);
        assertNull(run.matchingRun(draft, text));
    }

    @Test public void completePasteAfterAnIncompletePrefixKeepsTheFirstAttempt() {
        String text = "正文" + "文".repeat(2693);
        String prefix = text.substring(0, 2048);
        String draft = prefix + text;
        for (int size : new int[] {257, 1024, text.length()}) {
            var run = new PastedText.ImeRun("", 0, 0);
            run.advance(draft, prefix.length(), 10);
            run = run.matchingRun(draft, text);
            assertTrue(run.waiting());
            for (int i = 0; i < text.length(); i += size) {
                int end = prefix.length() + Math.min(i + size, text.length());
                run.advance(draft, end, 20 + i / size);
                if (run.waiting()) continue;
                run = run.matchingRun(draft, text);
                assertNotNull(run);
                assertEquals(end == draft.length(), run.complete());
            }
            assertTrue(run.complete());
            assertEquals(prefix.length(), run.start());
            assertEquals(prefix, draft.substring(0, run.start()));
        }
    }

    @Test public void changeNearTheEndDoesNotRescanEveryRepeatedChunk() {
        for (String line : List.of("文文文", "文\r\n")) {
            String clip = line.repeat(40000);
            String edited = clip.substring(0, clip.length() - 3) + "改" + clip.substring(clip.length() - 2);
            var draft = new CharSequence() {
                int reads;
                @Override public int length() { return edited.length(); }
                @Override public char charAt(int index) { reads++; return edited.charAt(index); }
                @Override public CharSequence subSequence(int start, int end) { return edited.substring(start, end); }
            };
            var run = new PastedText.ImeRun("", 0, 0);
            for (int i = 0; i < draft.length(); i += 257) {
                int end = Math.min(i + 257, draft.length());
                run.advance(draft, end, i / 257);
                if (run.waiting() || !PastedText.possibleIme(draft, 0, end)) continue;
                run = run.matchingRun(draft, clip);
                if (end < draft.length()) assertNotNull(run);
            }
            assertNull(run);
            assertTrue("draft reads: " + draft.reads, draft.reads < 5 * draft.length());
        }
    }

    @Test public void repeatedPromptStillFindsACompletePasteWithNormalizedLineBreaks() {
        String clip = "文".repeat(2000) + "\r\n".repeat(10);
        String draft = "文文文" + clip.replace("\r\n", "\n");
        var run = new PastedText.ImeRun("", 0, 0);
        for (int i = 1; i <= 3; i++) run.advance(draft, i, i);
        run.advance(draft, draft.length(), 4);
        run = run.matchingRun(draft, clip);
        assertTrue(run.complete());
        assertEquals(3, run.start());
    }

    @Test public void imeOnlyContinuesAtTheSameCaretWithinTheIdleWindow() {
        var run = new PastedText.ImeRun("前后", 1, 1);
        run.advance("前段后", 2, 50);
        assertFalse(run.continuesAt(2, 1, 100));
        assertFalse(run.continuesAt(1, 2, 100));
        assertFalse(run.continuesAt(1, 1, 100));
        assertFalse(run.continuesAt(2, 2, 49));
        assertTrue(run.continuesAt(2, 2, 50 + PastedText.ImeRun.WINDOW_MS));
        assertFalse(run.continuesAt(2, 2, 51 + PastedText.ImeRun.WINDOW_MS));
    }

    @Test public void emptyImeCallbacksAtTheCaretDoNotBreakOrExtendAPaste() {
        String text = "文".repeat(2695);
        var run = new PastedText.ImeRun("原文", 2, 0);
        run.advance(text, 1024, 100);
        assertTrue(run.continuesAfterEdit(1024, 0, 0, 900));
        assertFalse(run.continuesAfterEdit(1024, 0, 0, 101 + PastedText.ImeRun.WINDOW_MS));
        assertFalse(run.continuesAfterEdit(1023, 0, 0, 901));
        assertFalse(run.continuesAfterEdit(1024, 1, 0, 901));
        assertFalse(run.continuesAfterEdit(1024, 0, 1, 901));
        assertFalse(run.continuesAfterEdit(1024, 1, 1, 901));
        run.advance(text, 2048, 950);
        run = run.matchingRun(text, text);
        assertTrue(run.waiting());
        assertTrue(run.continuesAfterEdit(2048, 0, 0, 1000));
        run.advance(text, text.length(), 1050);
        assertTrue(run.matchingRun(text, text).complete());
        assertEquals("原文", run.replaced);
    }

    @Test public void segmentedImeRejectsShortSupplementaryTextAndRechecksTheCurrentClip() {
        String text = "𠀀".repeat(1999);
        var run = new PastedText.ImeRun("", 0, 0);
        run.advance(text, 2001, 0);
        run.advance(text, text.length(), 100);
        assertFalse(PastedText.possibleIme(text, 0, text.length()));
        assertNull(run.matchingRun(text, text));
        String clip = text + "甲";
        run.advance(clip, clip.length(), 200);
        assertTrue(PastedText.possibleIme(clip, 0, clip.length()));
        run = run.matchingRun(clip, clip + "尾");
        assertTrue(run.waiting());
        String inserted = clip + "尾";
        run.advance(inserted, inserted.length(), 300);
        assertFalse(run.waiting());
        assertNull(run.matchingRun(inserted, null));
        assertNull(run.matchingRun(inserted, "换" + inserted.substring(1)));
        assertNull(run.matchingRun(inserted, clip + "改"));
        assertTrue(run.matchingRun(inserted, inserted).complete());
    }

    @Test public void crlfSplitAcrossCommitsWaitsForTheLastLineFeed() {
        String clip = "文".repeat(2000) + "\r\n";
        var run = new PastedText.ImeRun("", 0, 0);
        run.advance(clip, 2000, 500);
        run = run.matchingRun(clip, clip);
        assertTrue(run.waiting());
        run.advance(clip, 2001, 510);
        run = run.matchingRun(clip, clip);
        assertFalse(run.complete());
        run.advance(clip, 2002, 520);
        assertTrue(run.matchingRun(clip, clip).complete());
    }

    @Test public void explicitConversionUsesTheSelectionOrWholeDraftWithoutSplittingSurrogates() {
        String text = "\ud840\udc00".repeat(16001);
        String draft = "前缀" + text + "后缀";
        var selected = PastedText.Selection.capture(draft, draft.length() - 2, 2);
        assertFalse(selected.whole());
        assertEquals(text, selected.text());
        assertEquals("前缀后缀", new StringBuilder(draft).delete(selected.start(), selected.end()).toString());
        assertTrue(PastedText.Selection.capture(draft, 2, 2).whole());
        assertNull(PastedText.Selection.capture(draft, 2, 3));
        assertNull(PastedText.Selection.capture(draft, 3, draft.length()));
        assertNull(PastedText.Selection.capture(draft, 0, draft.length()-3));
        assertNull(PastedText.Selection.capture(" ".repeat(18000), 0, 0));
    }

    @Test public void declinedAttachmentLeavesNativePasteAvailable() {
        String text = "x".repeat(2000);
        AtomicInteger calls = new AtomicInteger();
        assertFalse(PastedText.offer(text, value -> {
            assertSame(text, value);
            calls.incrementAndGet();
            return false;
        }));
        assertEquals(1, calls.get());
    }

    @Test public void automaticUploadRequiresMatchingVisibleAndLiveWritableSelections() throws Exception {
        JSONObject shown = new JSONObject().put("id", "one").put("writable", true);
        JSONObject row = new JSONObject(shown.toString());
        JSONObject latest = new JSONObject().put("computer", "pc").put("online", true)
            .put("selectedThreadId", "one").put("threads", new JSONArray().put(row));
        assertTrue(ComposeAttachments.canPasteText(shown, latest, "pc", "one"));
        assertFalse(ComposeAttachments.canPasteText(shown, null, "pc", "one"));
        assertFalse(ComposeAttachments.canPasteText(shown, latest, "other", "one"));
        assertFalse(ComposeAttachments.canPasteText(shown, latest, "pc", "two"));
        assertFalse(ComposeAttachments.canPasteText(shown, latest.put("selectedThreadId", "two"), "pc", "one"));
        latest.put("selectedThreadId", "one");
        assertFalse(ComposeAttachments.canPasteText(shown, latest.put("online", false), "pc", "one"));
        latest.put("online", true);
        assertFalse(ComposeAttachments.canPasteText(shown.put("writable", false), latest, "pc", "one"));
        shown.put("writable", true);
        row.put("writable", false);
        assertFalse(ComposeAttachments.canPasteText(shown, latest, "pc", "one"));
        row.remove("writable");
        assertFalse(ComposeAttachments.canPasteText(shown, latest, "pc", "one"));
        row.put("writable", true);
        latest.put("catalogAuthoritative", true).put("catalog", new JSONArray());
        assertFalse(ComposeAttachments.canPasteText(shown, latest, "pc", "one"));
    }

    @Test public void pasteCreatesOneScopedTextDraftOnlyAfterSelectionSync() throws Exception {
        String text = "文".repeat(2695);
        JSONObject row = new JSONObject().put("id", "new").put("writable", true)
            .put("ready", true).put("historyReady", true).put("turns", new JSONArray());
        JSONObject snapshot = MobileState.merge(null, new JSONObject().put("version", 1)
            .put("threads", new JSONArray().put(row)));
        JSONObject latest = MobileState.pruneCatalog(snapshot,
            new JSONArray().put(new JSONObject().put("id", "new")).put(new JSONObject().put("id", "old")));
        latest.put("computer", "pc").put("online", true).put("selectedThreadId", "old");
        JSONObject shown = MobileState.forDisplay(latest.getJSONArray("threads").getJSONObject(0), "new", false);
        List<Item> items = new ArrayList<>();
        java.util.function.Predicate<String> receive = value ->
            ComposeAttachments.canPasteText(shown, latest, "pc", "new") && items.add(Item.pasted("pc", "new", value));
        assertFalse(PastedText.offer(text, receive));
        latest.put("selectedThreadId", "new");
        assertTrue(PastedText.offer(text, receive));
        latest.put("catalog", new JSONArray());
        assertFalse(PastedText.offer(text, receive));
        assertEquals(1, items.size());
        Item item = items.get(0);
        assertTrue(item.belongsTo("pc", "new"));
        assertEquals(text, item.pendingText);
        assertTrue(item.name.endsWith(".txt"));
    }

    @Test public void utf8IsLosslessAcrossEncoderBoundariesIncludingWhitespaceAndNul() throws Exception {
        String text = " ".repeat(8191) + "\ud840\udc00\r\n\t文\u0000e\u0301\n".repeat(5000) + "  ";
        File file = folder.newFile();
        String checksum = PastedText.write(file, text, () -> false);
        assertArrayEquals(text.getBytes(StandardCharsets.UTF_8), Files.readAllBytes(file.toPath()));
        assertEquals(Digests.sha256(text), checksum);
    }

    @Test public void cancellationAndMalformedSurrogatesLeaveNoPartialCopy() throws Exception {
        File file = folder.newFile();
        AtomicInteger chunks = new AtomicInteger();
        assertThrows(InterruptedIOException.class, () ->
            PastedText.write(file, "a".repeat(30000), () -> chunks.incrementAndGet() == 2));
        assertFalse(file.exists());
        assertThrows(CharacterCodingException.class, () ->
            PastedText.write(file, "a".repeat(2000) + "\ud800", () -> false));
        assertFalse(file.exists());
    }

    private Item saved(String computer, String chat, String text) throws Exception {
        Item item = Item.pasted(computer, chat, text);
        item.file = new File(folder.getRoot(), item.id + ".bin");
        item.digest = PastedText.write(item.file, item.pendingText, () -> false);
        item.size = item.file.length();
        item.pendingText = null;
        return item;
    }

    @Test public void duplicateDetectionIsScopedAndOrdinaryFilesStillRequireMatchingNames() throws Exception {
        String text = "甲".repeat(2000);
        Item original = saved("pc", "one", text);
        Item duplicate = Item.pasted("pc", "one", text);
        assertNotEquals(original.id, duplicate.id);
        assertTrue(duplicate.duplicate(original, duplicate.name, Digests.sha256(text)));
        assertFalse(duplicate.duplicate(original, duplicate.name, Digests.sha256(text + "\n")));
        assertFalse(Item.pasted("pc", "two", text).duplicate(original, duplicate.name, original.digest));
        assertFalse(Item.pasted("other", "one", text).duplicate(original, duplicate.name, original.digest));
        duplicate.pasted = false;
        assertFalse(duplicate.duplicate(original, "other.txt", original.digest));
        assertTrue(duplicate.duplicate(original, original.name, original.digest));
        original.removed = true;
        assertFalse(duplicate.duplicate(original, original.name, original.digest));
    }

    @Test public void draftRestoresBytesAndRetryIdentityButNeverEmbedsClipboardInManifest() throws Exception {
        String text = "synthetic-line\r\n".repeat(501);
        Item original = saved("pc", "chat", text);
        Item saving = Item.pasted("pc", "chat", text);
        String json = ComposeAttachments.manifestSnapshot(List.of(original, saving));
        assertFalse(json.contains("synthetic-line"));
        assertFalse(json.contains(saving.id));
        List<Item> restored = new ArrayList<>();
        ComposeAttachments.restoreItems(folder.getRoot(), json, restored);
        assertEquals(1, restored.size());
        Item item = restored.get(0);
        assertTrue(item.belongsTo("pc", "chat"));
        assertFalse(item.belongsTo("pc", "new-chat"));
        assertFalse(item.belongsTo("new-pc", "chat"));
        assertTrue(item.pasted && item.waiting);
        assertNull(item.pendingText);
        assertEquals(original.id, item.id);
        assertEquals(original.name, item.name);
        assertTrue(item.name.endsWith(".txt"));
        assertEquals("text/plain", item.mime);
        assertEquals(original.digest, item.digest);
        assertEquals(original.size, item.size);
        assertArrayEquals(text.getBytes(StandardCharsets.UTF_8), Files.readAllBytes(item.file.toPath()));
        assertTrue(saving.duplicate(item, saving.name, original.digest));
    }

    @Test public void oldManifestsAndPausedOrAlreadyUploadedItemsDoNotRestartUnexpectedly() throws Exception {
        Item paused = saved("a", "chat", "x".repeat(2000));
        paused.paused = true;
        Item uploaded = saved("a", "chat", "y".repeat(2000));
        uploaded.serverId = "done";
        JSONObject legacy = new JSONObject(ComposeAttachments.manifestSnapshot(List.of(paused, uploaded)));
        legacy.getJSONArray("items").getJSONObject(1).remove("pasted");
        List<Item> restored = new ArrayList<>();
        ComposeAttachments.restoreItems(folder.getRoot(), legacy.toString(), restored);
        assertTrue(restored.get(0).paused);
        assertFalse(restored.get(0).waiting);
        assertFalse(restored.get(1).pasted);
        assertFalse(restored.get(1).waiting);
        assertEquals("done", restored.get(1).serverId);
    }

    @Test public void pendingFilesKeepSubmissionOrderAndFirstScopedMatchForSmallAndLargeBatches() throws Exception {
        Item removed = Item.pasted("a", "one", "removed");
        removed.removed = true;
        Item otherChat = Item.pasted("a", "two", "other chat");
        Item otherPc = Item.pasted("b", "one", "other computer");
        Item first = Item.pasted("a", "one", "first");
        Item duplicate = Item.pasted("a", "one", "duplicate");
        removed.serverId = otherChat.serverId = otherPc.serverId = first.serverId = duplicate.serverId = "text";
        first.name = "first.txt";
        Item image = Item.pasted("a", "one", "image");
        image.serverId = "photo";
        image.mime = "image/png";
        List<Item> items = new ArrayList<>(List.of(removed, otherChat, otherPc, first, duplicate, image));
        JSONArray submitted = new JSONArray().put("photo").put("missing").put("text").put("text");

        for (int extra : new int[]{0, 64}) {
            for (int i = 0; i < extra; i++) {
                Item item = Item.pasted("a", "one", "extra");
                item.serverId = "extra-" + i;
                items.add(item);
                submitted.put(item.serverId);
            }
            JSONArray files = ComposeAttachments.sentFiles(items, "a", "one", submitted, null);
            assertEquals(extra + 3, files.length());
            assertEquals("photo", files.getJSONObject(0).getString("uploadId"));
            assertEquals("image", files.getJSONObject(0).getString("kind"));
            assertEquals("first.txt", files.getJSONObject(1).getString("name"));
            assertEquals("document", files.getJSONObject(1).getString("kind"));
            assertTrue(files.getJSONObject(1).getBoolean("pendingSync"));
            assertEquals(files.getJSONObject(1).toString(), files.getJSONObject(2).toString());
            for (int i = 0; i < extra; i++) assertEquals("extra-" + i, files.getJSONObject(i + 3).getString("uploadId"));
            assertFalse(first.removed);
        }
    }

    @Test public void onlyConfirmedIdsInTheOriginalScopeAreTakenEvenAfterSwitching() {
        Item first = Item.pasted("a", "one", "first");
        Item later = Item.pasted("a", "one", "later");
        Item pending = Item.pasted("a", "one", "pending");
        Item other = Item.pasted("a", "two", "other");
        Item secondPc = Item.pasted("b", "one", "second");
        first.serverId = other.serverId = secondPc.serverId = "sent";
        later.serverId = "new";
        List<Item> items = new ArrayList<>(List.of(first, later, pending, other, secondPc));
        assertTrue(ComposeAttachments.takeSent(items, "a", "one", new JSONArray()).isEmpty());
        JSONArray confirmed = new JSONArray().put("sent").put("sent").put("");
        assertEquals(List.of(first), ComposeAttachments.takeSent(items, "a", "one", confirmed));
        assertTrue(first.removed);
        assertEquals(List.of(later, pending, other, secondPc), items);
        assertTrue(ComposeAttachments.takeSent(items, "a", "one", confirmed).isEmpty());
    }
}
