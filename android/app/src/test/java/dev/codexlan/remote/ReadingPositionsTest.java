package dev.codexlan.remote;

import static org.junit.Assert.*;

import java.util.List;
import org.json.JSONObject;
import org.junit.Test;

public class ReadingPositionsTest {
    private static ChatRows.Row row(String key) {
        return new ChatRows.Row(key, "message", new JSONObject());
    }

    @Test public void switchingKeepsStableKeyAndOffsetButLatestClearsTheMark() {
        ReadingPositions positions = new ReadingPositions();
        positions.save("pc", "a", List.of(row("1"), row("2")), 1, -117, 3);
        positions.save("pc", "b", List.of(row("3")), 0, 23, 0);
        assertNull(positions.get("other", "a"));
        ReadingPositions.Mark a = positions.get("pc", "a");
        assertEquals(2, a.find(List.of(row("0"), row("1"), row("2"), row("2"))));
        assertEquals(-1, a.find(List.of(row("1"))));
        assertEquals(-117, a.offset());
        assertEquals(3, a.pages());
        positions.save("pc", "a", List.of(), -1, 0, 0);
        assertNull(positions.get("pc", "a"));
        assertEquals(23, positions.get("pc", "b").offset());
        positions.forget("pc", "b");
        assertNull(positions.get("pc", "b"));
    }

    @Test public void memoryIsBoundedAndDropsOldComputersOnClear() {
        ReadingPositions positions = new ReadingPositions();
        for (int i = 0; i < 33; i++) positions.save("pc", ""+i, List.of(row("r")), 0, 1, 0);
        assertNull(positions.get("pc", "0"));
        assertNotNull(positions.get("pc", "32"));
        positions.clear();
        assertNull(positions.get("pc", "32"));
    }

    private static ReadingPositions.Restore reading() {
        ReadingPositions positions = new ReadingPositions();
        positions.save("pc", "a", List.of(row("1"), row("2"), row("old")), 2, -71, 1);
        return positions.resume("pc", "a");
    }

    @Test public void prependThenTransientMetadataPreservesTheUnlaidOutRowOnlyOnce() throws Exception {
        ReadingPositions positions = new ReadingPositions();
        ReadingPositions.Restore nav = positions.resume("pc", "a");
        JSONObject live = new JSONObject("{id:'a',ready:true,historyReady:true}");
        JSONObject partial = new JSONObject("{id:'a',ready:true,metadataOnly:true}");
        assertFalse(nav.preserveBeforeReplacement(live));
        assertTrue(nav.preserveBeforeReplacement(partial));
        TranscriptAnchor anchor = new TranscriptAnchor();
        anchor.read(false, 2, 1, -20);
        List<ChatRows.Row> prepended = List.of(row("older"), row("first"), row("reading"));
        long[] ids = {3, 1, 2};
        positions.save("pc", "a", prepended, anchor.resolve(ids.length, i -> ids[i]), anchor.top - 20, 2);
        nav = positions.resume("pc", "a");
        assertEquals("reading", positions.get("pc", "a").key());
        assertFalse(nav.preserveBeforeReplacement(partial));
        assertFalse(nav.preserveBeforeReplacement(null));
        assertNull(nav.resolve(List.of(row("tail")), partial, 0, live, 0, true));
        assertEquals(new ReadingPositions.Jump(1, -40),
            nav.resolve(List.of(row("first"), row("reading")), live, 0, live, 0, true));
        assertTrue(nav.preserveBeforeReplacement(null));
        nav.reviewApproval();
        assertFalse(nav.preserveBeforeReplacement(partial));
    }

    @Test public void pageArrivingBeforeItsRowsCannotTriggerFallbackOrExtraFetch() throws Exception {
        ReadingPositions.Restore nav = reading();
        JSONObject live = new JSONObject("{id:'a',ready:true,historyReady:true,historyPartial:true}");
        List<ChatRows.Row> recent = List.of(row("tail"));
        assertSame(ReadingPositions.Jump.OLDER, nav.resolve(recent, live, 0, live, 0, false));
        assertNull(nav.resolve(recent, live, 0, live, 1, false));
        assertNull(nav.resolve(recent, live, 0, live, 1, true));
        assertTrue(nav.pending());
        assertEquals(new ReadingPositions.Jump(1, -71),
            nav.resolve(List.of(row("head"), row("old"), row("tail")), live, 1, live, 1, true));
        assertFalse(nav.pending());
        assertNull(nav.resolve(recent, live, 1, live, 1, true));
    }

    @Test public void incompleteSnapshotsCannotConsumeMarkAndMissingRowEventuallyClamps() throws Exception {
        ReadingPositions.Restore nav = reading();
        JSONObject live = new JSONObject("{id:'a',ready:true,historyReady:true}");
        List<ChatRows.Row> shortList = List.of(row("only"));
        for (String flag : List.of("historyPending", "metadataOnly", "ownerPending")) {
            JSONObject pending = new JSONObject(live.toString()).put(flag, true);
            assertNull(nav.resolve(shortList, pending, 0, live, 0, false));
            assertNull(nav.resolve(shortList, live, 0, pending, 0, false));
        }
        assertNull(nav.resolve(List.of(), live, 0, live, 0, false));
        assertEquals(new ReadingPositions.Jump(0, -71), nav.resolve(shortList, live, 0, live, 0, false));
        live.put("historyPartial", true);
        nav = reading();
        assertSame(ReadingPositions.Jump.OLDER, nav.resolve(shortList, live, 1, live, 1, false));
        assertEquals(new ReadingPositions.Jump(0, -71), nav.resolve(shortList, live, 2, live, 2, false));
    }

    @Test public void userNavigationAndOtherSelectionsDoNotStealTheViewport() throws Exception {
        ReadingPositions.Restore nav = reading();
        assertFalse(nav.matches("other", "a"));
        assertFalse(nav.matches("pc", "b"));
        JSONObject a = new JSONObject("{id:'a',ready:true,historyReady:true}");
        JSONObject b = new JSONObject("{id:'b',ready:true,historyReady:true}");
        assertNull(nav.resolve(List.of(row("old")), b, 0, a, 0, true));
        assertTrue(nav.pending());
        nav.reviewApproval();
        nav.cancel();
        assertNull(nav.resolve(List.of(row("old")), a, 0, a, 0, true));
        assertFalse(nav.pending());
    }

    @Test public void approvalWaitsForMatchingRequestAndWinsOverReadingMark() throws Exception {
        ReadingPositions.Restore nav = reading();
        nav.reviewApproval();
        JSONObject active = new JSONObject("{id:'a',ready:true,approvals:[{id:'1',submitting:true},{id:'2',turnId:'now'}]}");
        ChatRows.Row stale = new ChatRows.Row("s", "approval", new JSONObject("{id:'2',turnId:'before'}"));
        ChatRows.Row card = new ChatRows.Row("c", "approval", active.getJSONArray("approvals").getJSONObject(1));
        assertNull(nav.resolve(List.of(stale, row("old")), active, 0, active, 0, false));
        assertEquals(new ReadingPositions.Jump(2, 0),
            nav.resolve(List.of(stale, row("old"), card), active, 0, active, 0, false));
        assertFalse(nav.pending());
        nav = reading();
        nav.reviewApproval();
        active.remove("approvals");
        assertEquals(new ReadingPositions.Jump(0, -71), nav.resolve(List.of(row("old"), card), active, 0, active, 0, false));
    }
}
