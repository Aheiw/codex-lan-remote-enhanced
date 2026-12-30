package dev.codexlan.remote;

import static org.junit.Assert.*;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONObject;
import org.json.JSONArray;
import org.junit.Test;

public class SidebarStatusTest {
    private final PendingArchives archives = new PendingArchives();

    private static List<JSONObject> catalog(int count) throws Exception {
        List<JSONObject> rows = new ArrayList<>();
        for (int i = 0; i < count; i++) rows.add(new JSONObject().put("id", "chat" + i));
        return rows;
    }

    @Test public void lostLiveRowsAreCheckedOnceRegardlessOfBroadcastOrder() throws Exception {
        for (boolean activityFirst : new boolean[]{false,true}) {
            SidebarStatus status = new SidebarStatus();
            List<JSONObject> rows = catalog(3);
            rows.get(0).put("ready",true).put("activeTurnId","running");
            rows.get(1).put("ready",true).put("activeTurnId","");
            status.applySnapshot(rows, archives);
            List<String> first = status.next(List.of(), archives);
            assertEquals(List.of("chat2"), first);
            assertTrue(status.completeBatch(first));
            rows.get(1).put("ready",false);
            if (activityFirst) status.observeThreads(new JSONArray(rows));
            assertTrue(status.applySnapshot(rows, archives));
            if (!activityFirst) status.observeThreads(new JSONArray(rows));
            assertFalse(status.applySnapshot(rows, archives));
            List<String> check = status.next(List.of(), archives);
            assertEquals(List.of("chat1"), check);
            assertTrue(status.completeBatch(check));
            assertTrue(status.merge(Map.of("chat1",true),100));
            assertFalse(status.checking());
            assertEquals(Set.of("chat0","chat1"), status.working.keySet());
        }
    }

    @Test public void repeatedBroadcastsUpdateWorkAndProtectOnlyConfirmedRowsFromLateReplies() throws Exception {
        SidebarStatus status = new SidebarStatus();
        List<JSONObject> rows = catalog(4);
        status.applySnapshot(rows, archives);
        List<String> pending = status.next(List.of(), archives);
        JSONObject running = rows.get(0).put("ready", true).put("activeTurnId", "turn");
        JSONObject idle = new JSONObject().put("id", "chat0").put("ready", true).put("activeTurnId", "");
        JSONObject outside = new JSONObject().put("id", "outside").put("ready", true).put("activeTurnId", "turn");
        JSONArray first = new JSONArray().put(running).put(outside);
        status.observeThreads(first);
        status.observeThreads(first);
        assertEquals(Set.of("chat0", "outside"), status.working.keySet());

        status.observeThreads(new JSONArray().put(outside).put(running).put(idle)
            .put(rows.get(1).put("ready", false)).put(rows.get(2).put("ready", true).put("ownerPending", true)));
        assertEquals(Set.of("outside"), status.working.keySet());
        status.observeThreads(new JSONArray());
        assertTrue(status.completeBatch(pending));
        Map<String, Boolean> reply = Map.of("chat0", true, "chat1", true, "chat2", true, "chat3", false);
        assertTrue(status.merge(reply, 100));
        assertEquals(Set.of("chat1", "chat2", "outside"), status.working.keySet());
        running.put("ready", false);
        assertFalse(status.applySnapshot(rows, archives));
        assertEquals(Set.of("chat1", "chat2"), status.working.keySet());
        assertTrue(status.merge(Map.of("chat0", true), 200));
    }

    @Test public void duplicateAndInvalidBroadcastRowsCannotHideDroppedSubscriptions() throws Exception {
        SidebarStatus status = new SidebarStatus();
        List<JSONObject> rows = catalog(4);
        status.applySnapshot(rows, archives);
        for (JSONObject row : rows) row.put("ready", true).put("activeTurnId", "");
        status.observeThreads(new JSONArray(rows));
        status.observeThreads(new JSONArray().put(rows.get(2)).put(rows.get(2)).put(rows.get(3)).put(rows.get(3)));
        assertTrue(status.merge(Map.of("chat0", true, "chat1", true, "chat2", true, "chat3", true), 0));
        assertEquals(Set.of("chat0", "chat1"), status.working.keySet());

        status.observeThreads(new JSONArray().put(rows.get(1)).put(rows.get(2))
            .put(new JSONObject().put("id", "chat2").put("ready", false))
            .put(rows.get(3).put("ready", false)).put("invalid")
            .put(new JSONObject().put("id", "").put("ready", true).put("activeTurnId", "turn")));
        status.observeThreads(null);
        assertEquals(Set.of("chat0"), status.working.keySet());
        assertEquals(List.of("chat3", "chat0"), status.next(List.of("chat1", "chat2", "chat3"), archives));
    }

    @Test public void broadcastsRetireScatteredSubscriptionsBeforeTheNewTail() throws Exception {
        SidebarStatus status = new SidebarStatus();
        List<JSONObject> rows = catalog(8);
        status.applySnapshot(rows, archives);
        for (JSONObject row : rows) row.put("ready", true).put("activeTurnId", "");
        status.observeThreads(new JSONArray(rows.subList(0, 6)));
        status.observeThreads(new JSONArray().put(rows.get(6)).put(rows.get(4)).put(rows.get(2))
            .put(rows.get(0)).put(rows.get(6)).put(rows.get(7)));

        List<String> first = status.next(List.of(), archives);
        assertEquals(List.of("chat1", "chat3", "chat5"), first);
        assertTrue(status.completeBatch(first));
        status.beginRound();
        status.observeThreads(new JSONArray().put(rows.get(7)).put(rows.get(2)));
        assertEquals(List.of("chat0", "chat1", "chat3", "chat4", "chat5", "chat6"),
            status.next(List.of(), archives));
    }

    @Test public void restoredAndCanceledRowsUseTheLastBroadcastBeforeDispatch() throws Exception {
        SidebarStatus status = new SidebarStatus();
        status.bind("pc");
        List<JSONObject> rows = catalog(16);
        rows.get(13).put("ready", true).put("activeTurnId", "");
        archives.begin("pc", "chat13");
        archives.begin("pc", "chat14");
        status.applySnapshot(rows, archives);
        List<String> pending = status.next(List.of(), archives);
        archives.clear();
        assertFalse(status.applySnapshot(rows, archives));
        status.cancelBatch(pending);

        JSONObject active = rows.get(0).put("ready", true).put("activeTurnId", "turn");
        status.observeThreads(new JSONArray().put(active).put(rows.get(13)));
        JSONArray swapped = new JSONArray().put(active).put(rows.get(14).put("ready", true).put("activeTurnId", ""));
        status.observeThreads(swapped);
        status.observeThreads(swapped);
        List<String> retry = status.next(List.of("chat0", "chat14", "chat13"), archives);
        assertEquals(List.of("chat13", "chat12", "chat15", "chat1", "chat2", "chat3", "chat4",
            "chat5", "chat6", "chat7", "chat8", "chat9"), retry);
        assertFalse(status.completeBatch(pending));
        assertTrue(status.completeBatch(retry));
        assertEquals(List.of("chat10", "chat11"), status.next(List.of(), archives));
    }

    @Test public void broadcastsDoNotReplaceDrawerCoverageOrReorderItsRechecks() throws Exception {
        for (boolean activityFirst : new boolean[]{false, true}) {
            SidebarStatus status = new SidebarStatus();
            List<JSONObject> rows = catalog(4);
            for (JSONObject row : rows) row.put("ready", true).put("activeTurnId", "");
            status.applySnapshot(rows, archives);
            assertTrue(status.next(List.of(), archives).isEmpty());
            status.observeThreads(new JSONArray().put(rows.get(2)).put(rows.get(0)).put(rows.get(2)));
            rows.get(0).put("ready", false);
            rows.get(2).put("ready", false);
            JSONArray newLive = new JSONArray().put(rows.get(3)).put(rows.get(1));
            if (activityFirst) status.observeThreads(newLive);
            assertTrue(status.applySnapshot(rows, archives));
            if (!activityFirst) status.observeThreads(newLive);
            assertFalse(status.applySnapshot(rows, archives));
            assertEquals(List.of("chat0", "chat2"), status.next(List.of(), archives));
        }
    }

    @Test public void interruptedScansLeaveNoStaleMarksForTheNextBroadcast() throws Exception {
        JSONObject broken = new JSONObject() {
            @Override public String optString(String name) { throw new IllegalStateException(); }
        };
        for (boolean drawer : new boolean[]{false, true}) {
            SidebarStatus status = new SidebarStatus();
            List<JSONObject> rows = catalog(3);
            for (JSONObject row : rows) row.put("ready", true).put("activeTurnId", "");
            status.applySnapshot(rows, archives);
            if (drawer) {
                assertThrows(IllegalStateException.class,
                    () -> status.applySnapshot(List.of(rows.get(0), broken, rows.get(2)), archives));
            } else {
                assertThrows(IllegalStateException.class,
                    () -> status.observeThreads(new JSONArray().put(rows.get(0)).put(broken)));
                assertEquals(List.of("chat1", "chat2"), status.next(List.of(), archives));
                status.beginRound();
            }
            status.observeThreads(new JSONArray().put(rows.get(1)));
            assertEquals(List.of("chat0", "chat2"), status.next(List.of(), archives));
        }
    }

    @Test public void resizingCatalogRechecksRowsThatLostLiveStatus() throws Exception {
        SidebarStatus status = new SidebarStatus();
        List<JSONObject> rows = catalog(2);
        rows.get(0).put("ready", true).put("activeTurnId", "turn");
        rows.get(1).put("ready", true).put("activeTurnId", "");
        status.applySnapshot(rows, archives);
        assertTrue(status.next(List.of(), archives).isEmpty());

        rows.get(0).put("ready", false);
        rows.add(new JSONObject().put("id", "new"));
        assertTrue(status.applySnapshot(rows, archives));
        assertEquals(Set.of("chat0"), status.working.keySet());
        assertEquals(List.of("chat0", "new"), status.next(List.of(), archives));

        rows.remove(2);
        rows.get(0).put("ready", true);
        rows.get(1).put("ownerPending", true);
        assertTrue(status.applySnapshot(rows, archives));
        assertEquals(List.of("chat1"), status.next(List.of(), archives));
    }

    @Test public void contiguousEditsKeepQueryOrderAndRetireRemovedLiveRows() throws Exception {
        List<String> original = List.of("chat0", "chat1", "chat2", "chat3", "chat4");
        for (int start : List.of(0, 2, 5)) {
            for (int count : List.of(1, 3)) {
                SidebarStatus status = new SidebarStatus();
                status.bind("pc");
                List<JSONObject> rows = catalog(5);
                status.applySnapshot(rows, archives);
                List<String> pending = status.next(List.of(), archives);
                assertTrue(archives.begin("pc", "chat1"));

                rows.add(start, new JSONObject().put("id", "live").put("ready", true).put("activeTurnId", "turn"));
                List<String> expected = new ArrayList<>(original);
                if (count == 3) {
                    rows.add(start + 1, new JSONObject().put("id", "first"));
                    rows.add(start + 2, new JSONObject().put("id", "second"));
                    expected.addAll(start, List.of("first", "second"));
                }
                expected.remove("chat1");
                assertTrue(status.applySnapshot(rows, archives));
                assertFalse(status.completeBatch(pending));
                assertEquals(Set.of("live"), status.working.keySet());
                List<String> expanded = status.next(List.of(), archives);
                assertEquals(expected, expanded);
                assertTrue(status.completeBatch(expanded));
                archives.finish("chat1");
                assertTrue(status.applySnapshot(rows, archives));
                List<String> restored = status.next(List.of(), archives);
                assertEquals(List.of("chat1"), restored);

                rows.subList(start, start + count).clear();
                assertTrue(status.applySnapshot(rows, archives));
                assertFalse(status.completeBatch(restored));
                assertFalse(status.merge(Map.of("live", true), 100));
                assertTrue(status.working.isEmpty());
                assertEquals(original, status.next(List.of(), archives));
            }
        }
    }

    @Test public void resizeWithALaterMoveRebuildsFromTheAlreadyObservedRows() throws Exception {
        SidebarStatus status = new SidebarStatus();
        List<JSONObject> rows = catalog(5);
        status.applySnapshot(rows, archives);
        JSONObject added = new JSONObject().put("id", "new").put("ready", true).put("activeTurnId", "turn");
        rows.get(1).put("ready", true).put("activeTurnId", "");
        List<JSONObject> grown = List.of(rows.get(0), added, rows.get(1), rows.get(2), rows.get(4), rows.get(3));
        assertTrue(status.applySnapshot(grown, archives));
        assertEquals(Set.of("new"), status.working.keySet());
        assertEquals(List.of("chat0", "chat2", "chat4", "chat3"), status.next(List.of(), archives));

        assertTrue(status.applySnapshot(rows, archives));
        assertTrue(status.working.isEmpty());
        assertEquals(List.of("chat0", "chat2", "chat3", "chat4"), status.next(List.of(), archives));
    }

    @Test public void duplicateAndBlankInsertionsOnlyRestartReadsForNewMembers() throws Exception {
        for (String invalid : List.of("chat0", "chat3", "")) {
            SidebarStatus status = new SidebarStatus();
            List<JSONObject> rows = catalog(5);
            status.applySnapshot(rows, archives);
            List<String> pending = status.next(List.of(), archives);
            rows.add(2, new JSONObject().put("id", invalid));
            assertFalse(status.applySnapshot(rows, archives));
            assertTrue(status.isPending(pending));
            rows.remove(2);
            assertFalse(status.applySnapshot(rows, archives));
            assertTrue(status.isPending(pending));
        }

        for (String invalid : List.of("new", "chat0", "chat3", "")) {
            SidebarStatus status = new SidebarStatus();
            List<JSONObject> rows = catalog(5);
            status.applySnapshot(rows, archives);
            List<String> pending = status.next(List.of(), archives);
            rows.add(2, new JSONObject().put("id", "new").put("ready", true).put("activeTurnId", "turn"));
            rows.add(3, new JSONObject().put("id", invalid).put("ready", false));
            assertTrue(status.applySnapshot(rows, archives));
            assertFalse(status.completeBatch(pending));
            assertEquals(Set.of("new"), status.working.keySet());
            List<String> expected = invalid.equals("chat3")
                ? List.of("chat0", "chat1", "chat3", "chat2", "chat4")
                : List.of("chat0", "chat1", "chat2", "chat3", "chat4");
            assertEquals(expected, status.next(List.of(), archives));
        }
    }

    @Test public void interruptedResizeKeepsMembershipUntilTheNextCompleteSnapshot() throws Exception {
        for (boolean growing : List.of(true, false)) {
            SidebarStatus status = new SidebarStatus();
            List<JSONObject> rows = catalog(6);
            status.applySnapshot(rows, archives);
            List<String> pending = status.next(List.of(), archives);
            List<JSONObject> interrupted = new ArrayList<>(rows);
            if (growing) interrupted.add(1, new JSONObject().put("id", "new"));
            else interrupted.remove(1);
            interrupted.set(3, new JSONObject() {
                @Override public String optString(String name) { throw new IllegalStateException(); }
            });
            assertThrows(IllegalStateException.class, () -> status.applySnapshot(interrupted, archives));
            assertFalse(status.merge(Map.of("new", true), 100));
            assertTrue(status.merge(Map.of("chat1", true), 100));
            assertFalse(status.applySnapshot(rows, archives));
            assertTrue(status.completeBatch(pending));
            assertEquals(Set.of("chat1"), status.working.keySet());
        }
    }

    @Test public void lostLiveRowsFollowCatalogOrderAfterAnEarlierRowBecomesLive() throws Exception {
        SidebarStatus status = new SidebarStatus();
        List<JSONObject> rows = catalog(2);
        rows.get(1).put("ready", true).put("activeTurnId", "");
        status.applySnapshot(rows, archives);
        assertTrue(status.completeBatch(status.next(List.of(), archives)));
        rows.get(0).put("ready", true).put("activeTurnId", "turn");
        assertFalse(status.applySnapshot(rows, archives));

        rows.get(0).put("ready", false);
        rows.get(1).put("ready", false);
        assertTrue(status.applySnapshot(rows, archives));
        assertEquals(List.of("chat0", "chat1"), status.next(List.of(), archives));
    }

    @Test public void liveResultsResolveOnlyTheirOwnMissingStatus() throws Exception {
        SidebarStatus status = new SidebarStatus();
        List<JSONObject> rows = catalog(2);
        status.applySnapshot(rows, archives);
        List<String> batch = status.next(List.of(), archives);
        assertTrue(status.completeBatch(batch));
        status.noteMissing(batch,Map.of());
        rows.get(0).put("ready",true).put("activeTurnId","");
        rows.get(1).put("ready",true).put("ownerPending",true).put("activeTurnId","");
        assertFalse(status.applySnapshot(rows, archives));
        assertTrue(status.roundIncomplete());
        rows.get(1).put("ownerPending",false).put("activeTurnId","task");
        assertFalse(status.applySnapshot(rows, archives));
        assertFalse(status.roundIncomplete());
        assertFalse(status.checking());
        assertEquals(Set.of("chat1"),status.working.keySet());
    }

    @Test public void secondTaskOnTheSameRowGetsItsOwnIdleConfirmation() throws Exception {
        SidebarStatus status = new SidebarStatus();
        List<JSONObject> rows = catalog(1);
        for (int start : new int[]{0,10000}) {
            rows.get(0).put("ready",true).put("activeTurnId","task"+start);
            status.applySnapshot(rows, archives);
            assertTrue(status.next(List.of(), archives).isEmpty());
            rows.get(0).put("ready",false);
            assertTrue(status.applySnapshot(rows, archives));
            assertTrue(status.completeBatch(status.next(List.of(), archives)));
            assertFalse(status.merge(Map.of("chat0",false),start));
            assertEquals(4000,status.delayAfterBatch(false,start));
            List<String> check = status.next(List.of(), archives);
            assertEquals(List.of("chat0"),check);
            assertTrue(status.completeBatch(check));
            assertTrue(status.merge(Map.of("chat0",false),start+4000));
            assertEquals(-1,status.delayAfterBatch(false,start+4000));
        }
    }

    @Test public void lostSubscriptionDuringAnotherIdleCheckGetsAFullGracePeriod() throws Exception {
        SidebarStatus status = new SidebarStatus();
        List<JSONObject> rows = catalog(2);
        rows.get(1).put("ready",true).put("activeTurnId","task");
        status.applySnapshot(rows, archives);
        assertTrue(status.completeBatch(status.next(List.of(), archives)));
        status.merge(Map.of("chat0",true),0);
        status.merge(Map.of("chat0",false),100);
        assertEquals(4000,status.delayAfterBatch(false,100));
        List<String> check = status.next(List.of(), archives);
        rows.get(1).put("ready",false);
        assertTrue(status.applySnapshot(rows, archives));
        assertTrue(status.completeBatch(check));
        assertTrue(status.merge(Map.of("chat0",false),4100));
        assertEquals(80,status.delayAfterBatch(false,4100));
        List<String> lost = status.next(List.of(), archives);
        assertEquals(List.of("chat1"),lost);
        assertTrue(status.completeBatch(lost));
        assertFalse(status.merge(Map.of("chat1",false),4180));
        assertEquals(4000,status.delayAfterBatch(false,4180));
        assertTrue(status.completeBatch(status.next(List.of(), archives)));
        assertTrue(status.merge(Map.of("chat1",false),8180));
        assertTrue(status.working.isEmpty());
    }

    @Test public void archiveWhileLeavingLiveDefersOnlyThatRowUntilRestored() throws Exception {
        SidebarStatus status = new SidebarStatus();
        status.bind("pc");
        List<JSONObject> rows = catalog(2);
        rows.get(1).put("ready",true).put("activeTurnId","task");
        status.applySnapshot(rows, archives);
        assertTrue(status.completeBatch(status.next(List.of(), archives)));
        archives.begin("pc","chat1");
        rows.get(1).put("ready",false);
        assertFalse(status.applySnapshot(rows, archives));
        assertFalse(status.checking());
        archives.finish("chat1");
        assertTrue(status.applySnapshot(rows, archives));
        assertEquals(List.of("chat1"),status.next(List.of(), archives));
    }

    @Test public void pinnedBackgroundChatIsWorkingOnFirstFrameAndReopen() throws Exception {
        SidebarStatus status = new SidebarStatus();
        status.bind("desktop");
        JSONObject pinned = new JSONObject().put("id","pinned").put("ready",true).put("metadataOnly",true)
            .put("activeTurnId","turn").put("runtimeStatus","active");
        JSONObject selected = new JSONObject().put("id","current").put("ready",true).put("activeTurnId","current-turn");
        status.observeThreads(new JSONArray().put(selected).put(pinned));
        for(int i=0;i<3;i++){
            status.beginRound();
            status.applySnapshot(List.of(pinned,selected));
            assertTrue(ConversationStatus.working(pinned,"current",status.working));
            assertTrue(ConversationStatus.working(selected,"current",status.working));
            assertTrue(status.next(List.of("pinned"), archives).isEmpty());
        }
        pinned.put("ownerPending",true).put("activeTurnId","").put("runtimeStatus","idle");
        status.applySnapshot(List.of(pinned,selected));
        assertTrue(status.working.containsKey("pinned"));
        pinned.put("ownerPending",false);
        status.applySnapshot(List.of(pinned,selected));
        assertEquals(Set.of("current"),status.working.keySet());
        assertFalse(status.merge(Map.of("pinned",true,"current",false), 3200));
        assertEquals(Set.of("current"),status.working.keySet());
        status.bind("other computer");
        assertTrue(status.working.isEmpty());
    }

    @Test public void onlyMetadataWithBothIdleSignalsCanClearWorkWhileHistoryIsPending() throws Exception {
        SidebarStatus status = new SidebarStatus();
        List<JSONObject> rows = catalog(4);
        status.applySnapshot(rows, archives);
        status.merge(Map.of("chat0", true, "chat1", true, "chat2", true, "chat3", true), 0);
        for (JSONObject row : rows) {
            row.put("ready", true).put("historyPending", true).put("metadataOnly", true)
                .put("activeTurnId", "").put("runtimeStatus", "idle");
        }
        rows.get(1).remove("metadataOnly");
        rows.get(2).remove("activeTurnId");
        rows.get(3).remove("runtimeStatus");
        status.observeThreads(new JSONArray(rows));
        List<String> recheck = List.of("chat1", "chat2", "chat3");
        assertEquals(Set.copyOf(recheck), status.working.keySet());
        assertEquals(recheck, status.next(recheck, archives));
    }

    @Test public void missingStatusKeepsLastConfirmedStateAcrossDrawerInstances() throws Exception {
        SidebarStatus status = new SidebarStatus();
        status.merge(Map.of("pinned",true), 0);
        status.beginRound();
        JSONObject row = new JSONObject().put("id","pinned").put("ready",true).put("metadataOnly",true)
            .put("activeTurnId","").put("runtimeStatus","unavailable");
        status.applySnapshot(List.of(row));
        assertTrue(status.working.containsKey("pinned"));
        assertEquals(List.of("pinned"), status.next(List.of("pinned"), archives));
        row.put("ownerWorking",true);
        status.applySnapshot(List.of(row));
        assertFalse(status.merge(Map.of("pinned",false), 22000));
        assertTrue(status.working.containsKey("pinned"));
    }

    @Test public void scrollingAndCollapsedGroupsCannotStarveOffscreenChats() throws Exception {
        List<JSONObject> rows = catalog(73);
        SidebarStatus status = new SidebarStatus();
        status.applySnapshot(rows);
        Set<String> seen = new HashSet<>();
        List<String> batch = status.next(List.of("chat61"), archives);
        assertEquals("chat61", batch.get(0));
        while (true) {
            assertTrue(batch.size() > 0 && batch.size() <= 12);
            for (String id : batch) assertTrue(seen.add(id));
            if (!status.more()) break;
            batch = status.next(seen.size() < 30 ? List.of("chat72") : List.of(), archives);
        }
        assertEquals(rows.size(), seen.size());
        for (JSONObject row : rows) assertTrue(seen.contains(row.getString("id")));
        assertTrue(status.next(List.of("chat72"), archives).isEmpty());
    }

    @Test public void oneBatchViewportFiltersDuplicatesAndIneligibleRowsBeforeFillingGaps() throws Exception {
        SidebarStatus status = new SidebarStatus();
        status.bind("pc");
        status.applySnapshot(catalog(14), archives);
        status.merge(Map.of("chat6", true, "chat2", true), 0);
        // The broadcast can leave a working ID outside the catalog after its subscription ends.
        status.observeThreads(new JSONArray().put(new JSONObject().put("id", "outside")
            .put("ready", true).put("activeTurnId", "run")));
        status.observeThreads(new JSONArray().put(new JSONObject().put("id", "chat4")
            .put("ready", true).put("activeTurnId", "run")));
        archives.begin("pc", "chat5");
        List<String> visible = List.of("chat10", "chat2", "outside", "chat10", "chat5", "chat4",
            "chat11", "chat7", "chat3", "chat1", "chat9", "chat12");
        List<String> first = status.next(visible, archives);
        assertEquals(List.of("chat10", "chat2", "chat11", "chat7", "chat3", "chat1",
            "chat9", "chat12", "chat6", "chat0", "chat8", "chat13"), first);
        assertFalse(status.more());
        status.cancelBatch(first);
        List<String> retry = status.next(visible, archives);
        assertEquals(first, retry);
        assertFalse(status.completeBatch(first));
        assertTrue(status.completeBatch(retry));
        assertFalse(status.checking());
    }

    @Test public void scrollingPutsTheNewViewportBeforeFirstViewportOverflowAndOffscreenWork() throws Exception {
        List<String> visible = new ArrayList<>();
        for (int i = 19; i >= 7; i--) visible.add("chat" + i);
        for (boolean working : new boolean[]{false, true}) {
            SidebarStatus status = new SidebarStatus();
            status.applySnapshot(catalog(20), archives);
            if (working) status.merge(Map.of("chat5", true), 0);
            List<String> first = status.next(visible, archives);
            assertEquals(visible.subList(0, 12), first);
            assertTrue(status.completeBatch(first));
            List<String> tail = status.next(List.of("chat1", "chat18", "chat1"), archives);
            assertEquals(working
                ? List.of("chat1", "chat7", "chat5", "chat0", "chat2", "chat3", "chat4", "chat6")
                : List.of("chat1", "chat7", "chat0", "chat2", "chat3", "chat4", "chat5", "chat6"), tail);
            assertTrue(status.completeBatch(tail));
            assertFalse(status.checking());
        }
    }

    @Test public void onlyExplicitSecondIdleClearsUnsubscribedChat() throws Exception {
        SidebarStatus status = new SidebarStatus();
        status.applySnapshot(List.of(new JSONObject().put("id","a"), new JSONObject().put("id","b")));
        status.next(List.of("a", "b"), archives);
        assertTrue(status.merge(Map.of("a", true), 0));
        assertTrue(status.merge(Map.of("b", true), 1000));
        assertFalse(status.merge(Map.of(), 3000));
        assertEquals(Set.of("a","b"), status.working.keySet());
        assertFalse(status.merge(Map.of("a", false), 4000));
        assertEquals(Set.of("a","b"), status.working.keySet());
        assertEquals(4000,status.queueIdleCheck(4000));
        assertEquals(List.of("a"), status.next(List.of("a", "b"), archives));
        assertFalse(status.merge(Map.of(), 16000));
        assertTrue(status.merge(Map.of("a",false), 16001));
        assertEquals(-1,status.queueIdleCheck(16002));
        assertEquals(Set.of("b"), status.working.keySet());
        status.merge(Map.of("b", true), 17000);
        status.clear();
        assertFalse(status.merge(Map.of(), 18000));
        assertTrue(status.working.isEmpty());
    }

    @Test public void incompleteSnapshotsKeepWorkingUntilAnExplicitIdleSnapshot() throws Exception {
        SidebarStatus status = new SidebarStatus();
        status.applySnapshot(List.of(new JSONObject()
            .put("id", "chat").put("ready", true).put("activeTurnId", "turn-1")));
        assertEquals(Set.of("chat"), status.working.keySet());

        // A metadata-only/partial row must not make the sidebar flicker idle.
        status.applySnapshot(List.of(new JSONObject().put("id", "chat").put("ready", false)));
        assertEquals(Set.of("chat"), status.working.keySet());

        status.applySnapshot(List.of(new JSONObject()
            .put("id", "chat").put("ready", true).put("activeTurnId", "")));
        assertTrue(status.working.isEmpty());
    }

    @Test public void emptyCatalogClearsOldWorkingEntries() throws Exception {
        SidebarStatus status = new SidebarStatus();
        status.applySnapshot(List.of(new JSONObject().put("id", "gone").put("ready", true).put("activeTurnId", "turn")));
        assertEquals(Set.of("gone"), status.working.keySet());
        assertTrue(status.applySnapshot(List.of()));
        assertFalse(status.merge(Map.of("gone", true), 10));
        status.observeThreads(new JSONArray().put(new JSONObject().put("id", "gone")
            .put("ready", true).put("activeTurnId", "stale")));
        assertFalse(status.applySnapshot(List.of()));
        assertTrue(status.working.isEmpty());
        assertFalse(status.needsRefresh());
        assertTrue(status.applySnapshot(List.of(new JSONObject().put("id", "new"))));
        assertTrue(status.needsRefresh());
        assertEquals(List.of("new"), status.next(List.of(), archives));
        assertFalse(status.applySnapshot(List.of(new JSONObject().put("id", "new").put("name", "Renamed"))));
        assertFalse(status.needsRefresh());
    }

    @Test public void stableSnapshotStillObservesLiveChangesAndPrunesStaleEntries() throws Exception {
        SidebarStatus status = new SidebarStatus();
        List<JSONObject> rows = catalog(2);
        status.applySnapshot(rows);

        status.observeThreads(new JSONArray().put(new JSONObject().put("id", "outside")
            .put("ready", true).put("activeTurnId", "late-turn")));
        assertTrue(status.working.containsKey("outside"));
        assertFalse(status.applySnapshot(rows));
        assertFalse(status.working.containsKey("outside"));

        rows.get(0).put("ready", true).put("activeTurnId", "live-turn");
        assertFalse(status.applySnapshot(rows));
        assertTrue(status.working.containsKey("chat0"));
    }

    @Test public void sameRowWithReplacedIdInvalidatesThePendingReadAndOldWorkingState() throws Exception {
        SidebarStatus status = new SidebarStatus();
        List<JSONObject> rows = catalog(2);
        status.applySnapshot(rows);
        status.merge(Map.of("chat1", true), 0);
        List<String> old = status.next(List.of(), archives);
        rows.get(1).put("id", "replacement").put("ready", true).put("activeTurnId", "live");
        assertTrue(status.applySnapshot(rows, archives));
        assertFalse(status.completeBatch(old));
        assertEquals(Set.of("replacement"), status.working.keySet());
        assertEquals(List.of("chat0"), status.next(List.of("chat1"), archives));
        assertFalse(status.applySnapshot(rows, archives));
    }

    @Test public void replacementRowsUpdateLiveEvidenceWithoutRestartingThePendingRead() throws Exception {
        SidebarStatus status = new SidebarStatus();
        List<JSONObject> rows = catalog(3);
        status.applySnapshot(rows, archives);
        List<String> batch = status.next(List.of(), archives);

        rows.set(0, new JSONObject().put("id", "chat0").put("ready", true).put("activeTurnId", ""));
        rows.set(1, new JSONObject().put("id", "chat1").put("ready", true).put("activeTurnId", "turn"));
        assertFalse(status.applySnapshot(rows, archives));
        assertEquals(Set.of("chat1"), status.working.keySet());
        rows = catalog(3);
        assertTrue(status.applySnapshot(rows, archives));
        assertTrue(status.completeBatch(batch));
        assertTrue(status.merge(Map.of("chat0", true, "chat1", false, "chat2", true), 100));
        assertEquals(Set.of("chat1", "chat2"), status.working.keySet());
        assertEquals(List.of("chat0", "chat1"), status.next(List.of(), archives));
    }

    @Test public void partialDuplicateCannotCancelLiveEvidenceForTheSameId() throws Exception {
        SidebarStatus status = new SidebarStatus();
        List<JSONObject> rows = catalog(2);
        rows.get(0).put("ready", true).put("activeTurnId", "turn");
        rows.add(new JSONObject().put("id", "chat0").put("ready", false));
        status.applySnapshot(rows, archives);
        assertFalse(status.applySnapshot(rows, archives));
        assertEquals(List.of("chat1"), status.next(List.of(), archives));
        assertEquals(Set.of("chat0"), status.working.keySet());
    }

    @Test public void reorderedLiveRowsProtectThePendingReadAndSetTheNextRoundOrder() throws Exception {
        SidebarStatus status = new SidebarStatus();
        List<JSONObject> rows = catalog(4);
        status.applySnapshot(rows, archives);
        List<String> pending = status.next(List.of(), archives);

        rows.get(3).put("ready", true).put("activeTurnId", "");
        rows.get(1).put("ready", true).put("activeTurnId", "");
        java.util.Collections.reverse(rows);
        assertFalse(status.applySnapshot(rows, archives));
        assertTrue(status.isPending(pending));

        rows = catalog(4);
        java.util.Collections.rotate(rows, 1);
        assertTrue(status.applySnapshot(rows, archives));
        assertTrue(status.completeBatch(pending));
        assertFalse(status.merge(Map.of("chat1", true, "chat3", true), 100));
        List<String> recheck = status.next(List.of(), archives);
        assertEquals(List.of("chat3", "chat1"), recheck);
        assertTrue(status.completeBatch(recheck));
        status.beginRound();
        assertEquals(List.of("chat3", "chat0", "chat1", "chat2"), status.next(List.of(), archives));
    }

    @Test public void reorderedDuplicatesAndBlankIdsKeepTheFirstLiveObservation() throws Exception {
        for (String invalid : List.of("chat0", "chat3", "added", "")) {
            SidebarStatus status = new SidebarStatus();
            List<JSONObject> rows = catalog(6);
            status.applySnapshot(rows, archives);
            List<String> pending = status.next(List.of(), archives);
            rows.get(0).put("ready", true).put("activeTurnId", "first");
            rows.get(3).put("ready", true).put("activeTurnId", "moved");
            String thirdId = invalid.equals("added") ? "added" : "chat4";
            JSONObject third = new JSONObject().put("id", thirdId).put("ready", true).put("activeTurnId", "turn");
            JSONObject partial = new JSONObject().put("id", invalid).put("ready", false);
            List<JSONObject> moved = List.of(rows.get(0), rows.get(3), third, partial, rows.get(5), rows.get(1));

            assertTrue(status.applySnapshot(moved, archives));
            assertFalse(status.completeBatch(pending));
            assertEquals(Set.of("chat0", "chat3", thirdId), status.working.keySet());
            assertEquals(List.of("chat5", "chat1"), status.next(List.of(), archives));
            assertFalse(status.applySnapshot(moved, archives));
        }
    }

    @Test public void replacementsAfterAMovePruneOldStatusAndRespectArchiveRestoration() throws Exception {
        SidebarStatus status = new SidebarStatus();
        status.bind("pc");
        List<JSONObject> rows = catalog(6);
        rows.get(2).put("ready", true).put("activeTurnId", "running");
        status.applySnapshot(rows, archives);
        List<String> pending = status.next(List.of(), archives);
        assertTrue(archives.begin("pc", "added"));
        List<JSONObject> moved = List.of(rows.get(0), rows.get(4), new JSONObject().put("id", "added"),
            rows.get(1), new JSONObject().put("id", "other"), rows.get(3));
        assertTrue(status.applySnapshot(moved, archives));
        assertFalse(status.completeBatch(pending));
        assertFalse(status.merge(Map.of("chat2", true, "chat5", true), 100));
        assertTrue(status.working.isEmpty());
        List<String> fresh = status.next(List.of("chat2", "chat5"), archives);
        assertEquals(List.of("chat0", "chat4", "chat1", "other", "chat3"), fresh);
        assertTrue(status.completeBatch(fresh));
        archives.finish("added");
        assertTrue(status.applySnapshot(moved, archives));
        assertEquals(List.of("added"), status.next(List.of(), archives));
    }

    @Test public void interruptedReorderCannotPublishPartialMembershipOrReuseStaleLiveMarks() throws Exception {
        SidebarStatus status = new SidebarStatus();
        List<JSONObject> rows = catalog(4);
        rows.get(3).put("ready", true).put("activeTurnId", "");
        status.applySnapshot(rows, archives);
        List<String> pending = status.next(List.of(), archives);
        JSONObject broken = new JSONObject() {
            @Override public String optString(String name) { throw new IllegalStateException(); }
        };
        List<JSONObject> interrupted = List.of(rows.get(2), new JSONObject().put("id", "new"), broken, rows.get(3));
        assertThrows(IllegalStateException.class, () -> status.applySnapshot(interrupted, archives));
        assertFalse(status.merge(Map.of("new", true), 100));
        rows.get(3).put("ready", false);
        assertTrue(status.applySnapshot(rows, archives));
        assertTrue(status.completeBatch(pending));
        assertEquals(List.of("chat3"), status.next(List.of(), archives));
    }

    @Test public void partialIdleRecheckCannotLoopAcrossBatchesOrEraseMissingStatus() throws Exception {
        SidebarStatus status = new SidebarStatus();
        List<JSONObject> rows = catalog(14);
        status.applySnapshot(rows);
        do {
            for (String id : status.next(List.of(), archives)) {
                status.merge(Map.of(id, true), 0);
                status.merge(Map.of(id, false), 100);
            }
        } while (status.more());
        assertEquals(4000, status.queueIdleCheck(100));
        do {
            for (String id : status.next(List.of(), archives)) {
                if (!id.equals("chat0")) status.merge(Map.of(id, false), 4100);
            }
            assertFalse(status.applySnapshot(rows));
        } while (status.more());
        assertEquals(Set.of("chat0"), status.working.keySet());
        assertEquals(-1, status.queueIdleCheck(4100));
        assertFalse(status.needsRefresh());

        status.beginRound();
        status.next(List.of("chat0"), archives);
        assertTrue(status.merge(Map.of("chat0", false), 5100));
        assertTrue(status.working.isEmpty());
    }

    @Test public void emptyLastBatchStillRechecksOnlyExplicitIdleFromEarlierBatch() throws Exception {
        SidebarStatus status = new SidebarStatus();
        status.applySnapshot(catalog(13));
        status.merge(Map.of("chat0", true, "chat1", true), 0);
        assertEquals(12, status.next(List.of("chat0", "chat1"), archives).size());
        assertFalse(status.merge(Map.of("chat0", false), 100));
        assertEquals(80, status.delayAfterBatch(false, 100));
        assertEquals(List.of("chat12"), status.next(List.of(), archives));
        assertFalse(status.merge(Map.of(), 500));
        assertEquals(3600, status.delayAfterBatch(true, 500));
        assertEquals(3100, status.refreshDelay(180, 1000));
        assertEquals(Set.of("chat0", "chat1"), status.working.keySet());

        assertEquals(List.of("chat0"), status.next(List.of("chat1"), archives));
        assertFalse(status.merge(Map.of("chat0", false), 4099));
        assertTrue(status.merge(Map.of("chat0", false), 4100));
        assertEquals(-1, status.delayAfterBatch(false, 4100));
        assertEquals(Set.of("chat1"), status.working.keySet());
        assertFalse(status.needsRefresh());
    }

    @Test public void liveOnlyTailStillFinishesRoundAndAnEmptyRecheckCannotLoop() throws Exception {
        SidebarStatus status = new SidebarStatus();
        status.applySnapshot(catalog(13));
        status.merge(Map.of("chat0", true, "chat1", true), 0);
        status.next(List.of("chat0", "chat1"), archives);
        status.merge(Map.of("chat0", false, "chat1", false), 100);
        status.observeThreads(new JSONArray()
            .put(new JSONObject().put("id","chat1").put("ready",true).put("activeTurnId","new"))
            .put(new JSONObject().put("id","chat12").put("ready",true).put("activeTurnId","live")));
        assertTrue(status.next(List.of(), archives).isEmpty());
        assertEquals(3800, status.delayAfterBatch(true, 300));
        assertEquals(List.of("chat0"), status.next(List.of(), archives));
        assertFalse(status.merge(Map.of(), 4200));
        assertEquals(-1, status.delayAfterBatch(true, 4200));
        assertEquals(Set.of("chat0", "chat1", "chat12"), status.working.keySet());
        assertFalse(status.needsRefresh());
    }

    @Test public void emptyResultsAloneNeverScheduleIdleAndSwitchDropsPendingDeadline() throws Exception {
        SidebarStatus status = new SidebarStatus();
        status.bind("first");
        status.applySnapshot(catalog(13));
        status.merge(Map.of("chat0", true), 0);
        status.next(List.of(), archives);
        assertEquals(1000, status.delayAfterBatch(true, 100));
        status.next(List.of(), archives);
        assertEquals(-1, status.delayAfterBatch(true, 1100));
        assertTrue(status.working.containsKey("chat0"));

        status.beginRound();
        status.next(List.of("chat0"), archives);
        status.merge(Map.of("chat0", false), 1200);
        status.next(List.of(), archives);
        assertEquals(3900, status.delayAfterBatch(true, 1300));
        status.bind("second");
        status.applySnapshot(catalog(1));
        assertEquals(0, status.refreshDelay(0, 1400));
        assertTrue(status.working.isEmpty());
        assertEquals(List.of("chat0"), status.next(List.of(), archives));
        assertEquals(-1, status.delayAfterBatch(true, 1400));
    }

    @Test public void completedRoundDoesNotStartAnotherPollingRoundOnScroll() throws Exception {
        SidebarStatus status = new SidebarStatus();
        status.applySnapshot(catalog(1));
        assertEquals(1, status.next(List.of("chat0"), archives).size());
        assertFalse(status.needsRefresh());
        assertTrue(status.next(List.of("chat0"), archives).isEmpty());
    }

    @Test public void incompleteStatusIsScopedToTheCurrentPollingRound() throws Exception {
        SidebarStatus status = new SidebarStatus();
        status.applySnapshot(catalog(2));
        status.noteMissing(List.of("chat0"), Map.of());
        assertTrue(status.roundIncomplete());
        status.beginRound();
        assertFalse(status.roundIncomplete());
        List<String> batch = status.next(List.of(), archives);
        status.noteMissing(batch, Map.of("chat0", true, "chat1", false));
        assertTrue(status.completeBatch(batch));
        assertFalse(status.roundIncomplete());
        status.beginRound();
        status.noteMissing(List.of("chat0"), Map.of());
        status.noteMissing(List.of("chat1"), Map.of("chat1", true));
        assertTrue(status.roundIncomplete());
    }

    @Test public void unknownStatusKeysCannotHideMissingRequestedRows() throws Exception {
        SidebarStatus status = new SidebarStatus();
        status.applySnapshot(catalog(2));
        List<String> batch = status.next(List.of(), archives);
        assertTrue(status.completeBatch(batch));
        status.noteMissing(batch, Map.of("chat0", true, "outside", false));
        assertTrue(status.roundIncomplete());
    }

    @Test public void overviewWaitsForLastResponseAndManualRefreshKeepsConfirmedWork() throws Exception {
        SidebarStatus status = new SidebarStatus();
        status.applySnapshot(catalog(1));
        List<String> last = status.next(List.of(), archives);
        assertFalse(status.needsRefresh());
        assertTrue(status.checking());
        assertTrue(status.completeBatch(last));
        assertFalse(status.checking());
        status.merge(Map.of("chat0", true), 100);
        status.beginRound();
        assertTrue(status.checking());
        assertTrue(status.working.containsKey("chat0"));
        List<String> newRound = status.next(List.of(), archives);
        assertFalse(status.completeBatch(last));
        assertTrue(status.checking());
        assertTrue(status.completeBatch(newRound));
        assertFalse(status.checking());
    }

    @Test public void interruptedTailResumesOnlyUnfinishedIdsAndSkipsNewLiveEntries() throws Exception {
        SidebarStatus status = new SidebarStatus();
        status.applySnapshot(catalog(14));
        List<String> first = status.next(List.of(), archives);
        assertTrue(status.completeBatch(first));
        assertFalse(status.completeBatch(first));
        assertEquals(80, status.delayAfterBatch(false, 100));
        List<String> tail = status.next(List.of(), archives);
        assertEquals(List.of("chat12", "chat13"), tail);
        assertFalse(status.needsRefresh());
        status.cancelBatch(tail);
        assertTrue(status.needsRefresh());
        status.observeThreads(new JSONArray().put(new JSONObject().put("id", "chat12")
            .put("ready", true).put("activeTurnId", "now-live")));
        List<String> resumed = status.next(List.of(), archives);
        assertEquals(List.of("chat13"), resumed);
        assertFalse(status.completeBatch(tail));
        assertTrue(status.completeBatch(resumed));
        assertEquals(-1, status.delayAfterBatch(true, 200));
        assertFalse(status.needsRefresh());
    }

    @Test public void canceledIdleReadDoesNotOpenAnotherFollowupOrClearWithoutEvidence() throws Exception {
        SidebarStatus status = new SidebarStatus();
        status.applySnapshot(catalog(2));
        status.merge(Map.of("chat0", true, "chat1", true), 0);
        assertTrue(status.completeBatch(status.next(List.of(), archives)));
        status.merge(Map.of("chat0", false), 100);
        assertEquals(4000, status.delayAfterBatch(false, 100));
        List<String> check = status.next(List.of(), archives);
        status.cancelBatch(check);
        assertEquals(0, status.refreshDelay(0, 4500));
        List<String> retry = status.next(List.of(), archives);
        assertEquals(List.of("chat0"), retry);
        assertFalse(status.completeBatch(check));
        assertTrue(status.completeBatch(retry));
        assertEquals(-1, status.delayAfterBatch(true, 4600));
        assertEquals(Set.of("chat0", "chat1"), status.working.keySet());
    }

    @Test public void busyTailRetriesOnlyUnfinishedRowsAndRespectsNewLiveEvidence() throws Exception {
        SidebarStatus status = new SidebarStatus();
        List<JSONObject> rows = catalog(14);
        status.applySnapshot(rows);
        assertTrue(status.completeBatch(status.next(List.of(), archives)));
        List<String> tail = status.next(List.of(), archives);
        status.gatewayBusy(tail, 100);
        assertTrue(status.checking());
        assertFalse(status.roundIncomplete());
        assertEquals(600, status.refreshDelay(0, 300));
        assertEquals(900, status.refreshDelay(900, 300));
        rows.get(12).put("ready", true).put("activeTurnId", "live");
        assertFalse(status.applySnapshot(rows, archives));
        List<String> retry = status.next(List.of("chat0"), archives);
        assertEquals(List.of("chat13"), retry);
        status.gatewayBusy(tail, 900);
        assertTrue(status.completeBatch(retry));
        assertEquals(-1, status.delayAfterBatch(false, 900));
        assertFalse(status.roundIncomplete());
        assertEquals(Set.of("chat12"), status.working.keySet());
    }

    @Test public void repeatedBusyStopsTheWholeRoundButManualRefreshStartsClean() throws Exception {
        SidebarStatus status = new SidebarStatus();
        status.applySnapshot(catalog(73));
        status.merge(Map.of("chat0", true), 0);
        long now = 0;
        for (long delay : new long[]{800, 1600, 3200}) {
            status.gatewayBusy(status.next(List.of(), archives), now);
            assertTrue(status.checking());
            assertEquals(delay, status.refreshDelay(0, now));
            now += delay;
        }
        status.gatewayBusy(status.next(List.of(), archives), now);
        assertFalse(status.checking());
        assertFalse(status.more());
        assertTrue(status.roundIncomplete());
        assertTrue(status.next(List.of(), archives).isEmpty());
        assertEquals(Set.of("chat0"), status.working.keySet());
        status.beginRound();
        assertFalse(status.roundIncomplete());
        assertEquals(0, status.refreshDelay(0, now));
        status.gatewayBusy(status.next(List.of(), archives), now);
        assertEquals(800, status.refreshDelay(0, now));
    }

    @Test public void busyIdleCheckKeepsGraceAndCannotStartAnotherIdleRound() throws Exception {
        SidebarStatus status = new SidebarStatus();
        status.applySnapshot(catalog(2));
        status.merge(Map.of("chat0", true, "chat1", true), 0);
        status.gatewayBusy(status.next(List.of(), archives), 0);
        assertTrue(status.completeBatch(status.next(List.of(), archives)));
        assertFalse(status.merge(Map.of("chat0", false, "chat1", false), 800));
        assertEquals(4000, status.delayAfterBatch(false, 800));
        status.gatewayBusy(status.next(List.of(), archives), 4800);
        assertEquals(800, status.refreshDelay(0, 4800));
        assertEquals(Set.of("chat0", "chat1"), status.working.keySet());
        List<String> retry = status.next(List.of(), archives);
        status.cancelBatch(retry);
        status.gatewayBusy(status.next(List.of(), archives), 5600);
        assertEquals(1600, status.refreshDelay(0, 5600));
        assertTrue(status.completeBatch(status.next(List.of(), archives)));
        assertTrue(status.merge(Map.of("chat0", false), 7200));
        assertEquals(Set.of("chat1"), status.working.keySet());
        assertEquals(-1, status.delayAfterBatch(false, 7200));
    }

    @Test public void replacingCatalogOrComputerDropsBusyDeadlineAndRejectsLateBusy() throws Exception {
        SidebarStatus status = new SidebarStatus();
        status.bind("first");
        status.applySnapshot(catalog(2));
        List<String> old = status.next(List.of(), archives);
        status.gatewayBusy(old, 100);
        assertTrue(status.applySnapshot(catalog(1), archives));
        assertEquals(0, status.refreshDelay(0, 200));
        List<String> current = status.next(List.of(), archives);
        status.gatewayBusy(old, 300);
        assertTrue(status.isPending(current));
        status.gatewayBusy(current, 400);
        assertEquals(800, status.refreshDelay(0, 400));
        status.bind("second");
        status.applySnapshot(catalog(1));
        List<String> other = status.next(List.of(), archives);
        status.gatewayBusy(current, 500);
        assertEquals(0, status.refreshDelay(0, 500));
        assertTrue(status.completeBatch(other));
    }

    @Test public void oldRequestsCannotFinishOrRequeueMatchingIdsAfterRebindOrNewRound() throws Exception {
        SidebarStatus status = new SidebarStatus();
        status.bind("first");
        status.applySnapshot(catalog(2));
        List<String> old = status.next(List.of(), archives);
        status.bind("second");
        assertFalse(status.boundTo("first"));
        status.applySnapshot(catalog(2));
        List<String> second = status.next(List.of(), archives);
        assertEquals(old, second);
        assertFalse(status.isPending(old));
        assertTrue(status.isPending(second));
        assertFalse(status.completeBatch(old));
        status.cancelBatch(old);
        assertFalse(status.needsRefresh());
        status.beginRound();
        List<String> current = status.next(List.of(), archives);
        assertEquals(second, current);
        status.cancelBatch(second);
        assertFalse(status.completeBatch(second));
        assertTrue(status.completeBatch(current));
        assertFalse(status.needsRefresh());

        status.beginRound();
        List<String> removed = status.next(List.of(), archives);
        status.applySnapshot(catalog(1));
        status.cancelBatch(removed);
        assertEquals(List.of("chat0"), status.next(List.of(), archives));
    }

    @Test public void sameSizeLiveSwapBetweenBatchesRechecksOnlyTheLostSubscription() throws Exception {
        SidebarStatus status = new SidebarStatus();
        List<JSONObject> rows = catalog(27);
        rows.get(24).put("ready", true).put("activeTurnId", "old");
        rows.get(26).put("ready", true).put("activeTurnId", "");
        status.applySnapshot(rows, archives);
        List<String> first = status.next(List.of(), archives);
        assertEquals(12, first.size());
        assertFalse(status.applySnapshot(rows, archives));

        rows.get(24).put("ready", false);
        rows.get(25).put("ready", true).put("activeTurnId", "new");
        assertFalse(status.applySnapshot(rows, archives));
        assertTrue(status.completeBatch(first));
        List<String> second = status.next(List.of("chat25", "chat24", "chat26"), archives);
        assertEquals(List.of("chat24", "chat12", "chat13", "chat14", "chat15", "chat16",
            "chat17", "chat18", "chat19", "chat20", "chat21", "chat22"), second);
        assertTrue(status.completeBatch(second));

        rows.get(23).put("ready", true).put("activeTurnId", "");
        assertFalse(status.applySnapshot(rows));
        assertTrue(status.next(List.of("chat23"), archives).isEmpty());
        assertFalse(status.checking());
    }

    @Test public void restoringAnOrdinaryRowKeepsLiveExclusionsForTheCanceledBatchAndTail() throws Exception {
        SidebarStatus status = new SidebarStatus();
        status.bind("pc");
        List<JSONObject> rows = catalog(16);
        rows.get(15).put("ready", true).put("activeTurnId", "");
        archives.begin("pc", "chat14");
        status.applySnapshot(rows, archives);
        List<String> first = status.next(List.of(), archives);

        rows.get(0).put("ready", true).put("activeTurnId", "running");
        rows.get(12).put("ready", true).put("activeTurnId", "running");
        status.observeThreads(new JSONArray(rows));
        status.cancelBatch(first);
        java.util.Collections.reverse(rows);
        archives.finish("chat14");
        assertFalse(status.applySnapshot(rows, archives));

        List<String> retry = status.next(List.of("chat0", "chat12", "chat14"), archives);
        assertEquals(List.of("chat14", "chat13", "chat1", "chat2", "chat3", "chat4",
            "chat5", "chat6", "chat7", "chat8", "chat9", "chat10"), retry);
        assertFalse(status.completeBatch(first));
        assertTrue(status.completeBatch(retry));
        assertEquals(List.of("chat11"), status.next(List.of(), archives));
    }

    @Test public void restoredRowsFollowSubscriptionChangesUntilDispatchWhileTheTailIsInFlight() throws Exception {
        SidebarStatus status = new SidebarStatus();
        status.bind("pc");
        List<JSONObject> rows = catalog(4);
        rows.get(0).put("ready", true).put("activeTurnId", "");
        archives.begin("pc", "chat0");
        archives.begin("pc", "chat3");
        status.applySnapshot(rows, archives);
        List<String> tail = status.next(List.of(), archives);
        assertEquals(List.of("chat1", "chat2"), tail);

        archives.clear();
        assertTrue(status.applySnapshot(rows, archives));
        JSONObject idle = rows.get(1).put("ready", true).put("activeTurnId", "");
        JSONObject running = rows.get(3).put("ready", true).put("activeTurnId", "running");
        status.observeThreads(new JSONArray().put(idle).put(running));
        status.observeThreads(new JSONArray().put(running));
        assertTrue(status.completeBatch(tail));
        assertTrue(status.merge(Map.of("chat1", true, "chat2", true), 100));
        assertEquals(Set.of("chat2", "chat3"), status.working.keySet());
        assertEquals(List.of("chat0"), status.next(List.of("chat3"), archives));
    }

    @Test public void restoringAnAlreadyLiveArchiveDuringPollingKeepsItOutOfTheTail() throws Exception {
        SidebarStatus status = new SidebarStatus();
        status.bind("pc");
        List<JSONObject> rows = catalog(17);
        rows.get(13).put("ready", true).put("activeTurnId", "running");
        rows.get(16).put("ready", true).put("activeTurnId", "");
        archives.begin("pc", "chat13");
        archives.begin("pc", "chat14");
        status.applySnapshot(rows, archives);
        List<String> first = status.next(List.of(), archives);
        assertEquals(12, first.size());
        archives.finish("chat13");
        archives.finish("chat14");
        assertFalse(status.applySnapshot(rows, archives));
        assertTrue(status.completeBatch(first));
        List<String> tail = status.next(List.of("chat13", "chat14"), archives);
        assertEquals(List.of("chat14", "chat12", "chat15"), tail);
        assertTrue(status.completeBatch(tail));
        assertFalse(status.checking());
    }

    @Test public void batchesUseLatestArchiveExclusionsAndRestoreFailedArchives() throws Exception {
        SidebarStatus status = new SidebarStatus();
        status.bind("pc");
        status.applySnapshot(catalog(16));
        status.merge(Map.of("chat14", true), 0);
        assertEquals("chat14", status.next(List.of(), archives).get(0));
        archives.begin("pc", "chat14");
        archives.begin("pc", "chat15");
        List<String> batch = status.next(List.of("chat15", "chat13"), archives);
        assertEquals("chat13", batch.get(0));
        assertFalse(batch.contains("chat14"));
        assertFalse(batch.contains("chat15"));
        assertTrue(status.working.containsKey("chat14"));
        assertEquals(List.of("chat11", "chat12"), status.next(List.of(), archives));
        assertFalse(status.needsRefresh());

        archives.finish("chat15");
        assertEquals("chat15", status.next(List.of("chat15"), archives).get(0));
        archives.finish("chat14");
        assertEquals("chat14", status.next(List.of(), archives).get(0));
    }

    @Test public void onlyChangesToHiddenCatalogMembersRestartTheNextBatch() throws Exception {
        SidebarStatus status = new SidebarStatus();
        status.bind("pc");
        archives.begin("pc", "chat13");
        archives.begin("pc", "outside");
        status.applySnapshot(catalog(28), archives);
        assertTrue(status.completeBatch(status.next(List.of(), archives)));

        archives.finish("outside");
        archives.begin("pc", "elsewhere");
        List<String> second = status.next(List.of("chat13"), archives);
        assertEquals("chat12", second.get(0));
        assertEquals("chat14", second.get(1));
        assertTrue(status.completeBatch(second));

        // The pending count stays the same while the hidden catalog ID changes.
        archives.finish("chat13");
        archives.begin("pc", "chat14");
        List<String> restarted = status.next(List.of("chat14", "chat13"), archives);
        assertEquals("chat13", restarted.get(0));
        assertEquals("chat0", restarted.get(1));
        assertTrue(status.completeBatch(restarted));
        archives.finish("chat14");
        List<String> restored = status.next(List.of("chat14"), archives);
        assertEquals("chat14", restored.get(0));
        assertEquals("chat0", restored.get(1));
        assertTrue(status.completeBatch(restored));
    }

    @Test public void pendingArchiveFollowsCatalogGrowthAndTheCurrentComputer() throws Exception {
        SidebarStatus status = new SidebarStatus();
        status.bind("pc");
        archives.begin("pc", "chat2");
        status.applySnapshot(catalog(2));
        assertTrue(status.completeBatch(status.next(List.of(), archives)));
        status.applySnapshot(catalog(3));
        List<String> grown = status.next(List.of("chat2"), archives);
        assertEquals(List.of("chat0", "chat1"), grown);
        assertTrue(status.completeBatch(grown));

        archives.clear();
        archives.begin("other", "chat2");
        List<String> restored = status.next(List.of("chat2"), archives);
        assertEquals(List.of("chat2", "chat0", "chat1"), restored);
        assertTrue(status.completeBatch(restored));
        status.bind("other");
        status.applySnapshot(catalog(3));
        assertEquals(List.of("chat0", "chat1"), status.next(List.of("chat2"), archives));
    }

    @Test public void restoredRowsReopenCompletedPollingWithoutRepeatingOtherBatches() throws Exception {
        SidebarStatus status = new SidebarStatus();
        status.bind("pc");
        List<JSONObject> rows = catalog(26);
        archives.begin("pc", "chat2");
        archives.begin("pc", "chat3");
        status.applySnapshot(rows, archives);
        for (int i = 0; i < 2; i++) {
            List<String> ids = status.next(List.of(), archives);
            assertEquals(12, ids.size());
            assertTrue(status.completeBatch(ids));
        }
        status.noteMissing(List.of("chat0"), Map.of());
        assertFalse(status.checking());
        archives.begin("pc", "outside");
        assertFalse(status.applySnapshot(rows, archives));
        archives.finish("chat2");
        assertTrue(status.applySnapshot(rows, archives));
        assertTrue(status.needsRefresh());
        assertFalse(status.applySnapshot(rows, archives));
        List<String> retry = status.next(List.of("chat4", "chat3"), archives);
        assertEquals(List.of("chat2"), retry);
        assertTrue(status.completeBatch(retry));
        assertTrue(status.roundIncomplete());
        assertFalse(status.checking());

        // A successful archive removes the row from the catalog, not just the exclusion.
        archives.finish("chat3");
        rows.remove(3);
        assertTrue(status.applySnapshot(rows, archives));
        assertFalse(status.next(List.of("chat3"), archives).contains("chat3"));
    }

    @Test public void restorationWhileTailIsInFlightRetainsItsResponseAndSkipsNewLiveRows() throws Exception {
        SidebarStatus status = new SidebarStatus();
        status.bind("pc");
        List<JSONObject> rows = catalog(3);
        archives.begin("pc", "chat1");
        archives.begin("pc", "chat2");
        status.applySnapshot(rows, archives);
        List<String> tail = status.next(List.of(), archives);
        assertEquals(List.of("chat0"), tail);
        archives.finish("chat1");
        archives.finish("chat2");
        rows.get(2).put("ready", true).put("activeTurnId", "live");
        assertTrue(status.applySnapshot(rows, archives));
        assertTrue(status.isPending(tail));
        assertTrue(status.completeBatch(tail));
        assertEquals(80, status.delayAfterBatch(false, 10));
        List<String> retry = status.next(List.of(), archives);
        assertEquals(List.of("chat1"), retry);
        assertTrue(status.completeBatch(retry));
        assertEquals(-1, status.delayAfterBatch(false, 90));
        assertEquals(Set.of("chat2"), status.working.keySet());
    }

    @Test public void onlyCatalogMembershipChangesInvalidateTheActiveRead() throws Exception {
        SidebarStatus status = new SidebarStatus();
        List<JSONObject> rows = catalog(13);
        status.applySnapshot(rows, archives);
        assertFalse(status.isPending(null));
        List<String> batch = status.next(List.of(), archives);
        java.util.Collections.reverse(rows);
        assertFalse(status.applySnapshot(rows, archives));
        assertTrue(status.isPending(batch));
        rows.set(0, new JSONObject().put("id", "new"));
        assertTrue(status.applySnapshot(rows, archives));
        assertFalse(status.isPending(batch));
        status.cancelBatch(batch);
        List<String> replacement = status.next(List.of(), archives);
        assertEquals("new", replacement.get(0));
        assertTrue(status.applySnapshot(List.of(), archives));
        assertFalse(status.isPending(replacement));
        assertFalse(status.checking());
    }

    @Test public void successiveRestorationsShareOneScheduledBatch() throws Exception {
        SidebarStatus status = new SidebarStatus();
        status.bind("pc");
        List<JSONObject> rows = catalog(14);
        archives.begin("pc", "chat2");
        archives.begin("pc", "chat3");
        status.applySnapshot(rows, archives);
        assertTrue(status.completeBatch(status.next(List.of(), archives)));
        archives.finish("chat2");
        assertTrue(status.applySnapshot(rows, archives));
        archives.finish("chat3");
        assertFalse(status.applySnapshot(rows, archives));
        List<String> resumed = status.next(List.of("chat3"), archives);
        assertEquals(List.of("chat3", "chat2"), resumed);
        assertTrue(status.completeBatch(resumed));
        assertFalse(status.checking());
    }

    @Test public void newerLiveEvidenceOutlastsSubscriptionUntilPendingReplyIsMerged() throws Exception {
        SidebarStatus status = new SidebarStatus();
        List<JSONObject> rows = catalog(3);
        status.applySnapshot(rows);
        List<String> batch = status.next(List.of(), archives);
        status.observeThreads(new JSONArray()
            .put(new JSONObject().put("id", "chat0").put("ready", true).put("activeTurnId", ""))
            .put(new JSONObject().put("id", "chat1").put("ready", true).put("activeTurnId", "turn")));
        assertFalse(status.applySnapshot(rows));
        assertTrue(status.completeBatch(batch));
        assertTrue(status.merge(Map.of("chat0", true, "chat1", false, "chat2", true), 100));
        assertEquals(Set.of("chat1", "chat2"), status.working.keySet());
        assertEquals(-1, status.delayAfterBatch(false, 100));

        status.beginRound();
        assertTrue(status.completeBatch(status.next(List.of(), archives)));
        assertTrue(status.merge(Map.of("chat0", true, "chat1", false), 4200));
        assertEquals(Set.of("chat0", "chat1", "chat2"), status.working.keySet());
        assertEquals(4000, status.delayAfterBatch(false, 4200));
    }

    @Test public void pendingLiveGuardDoesNotMaskANewReadAfterCancel() throws Exception {
        SidebarStatus status = new SidebarStatus();
        List<JSONObject> rows = catalog(1);
        status.applySnapshot(rows);
        List<String> old = status.next(List.of(), archives);
        rows.get(0).put("ready", true).put("activeTurnId", "");
        status.applySnapshot(rows);
        status.cancelBatch(old);
        status.applySnapshot(catalog(1));
        List<String> retry = status.next(List.of(), archives);
        assertEquals(old, retry);
        assertFalse(status.completeBatch(old));
        assertTrue(status.completeBatch(retry));
        assertTrue(status.merge(Map.of("chat0", true), 300));
    }

    @Test public void multipleLiveUpdatesProtectOnlyConfirmedIdsInTheCurrentBatch() throws Exception {
        SidebarStatus status = new SidebarStatus();
        List<JSONObject> rows = catalog(13);
        status.applySnapshot(rows);
        List<String> first = status.next(List.of(), archives);
        rows.get(0).put("ready", true).put("runtimeStatus", "idle");
        status.applySnapshot(rows);
        status.observeThreads(new JSONArray()
            .put(new JSONObject().put("id", "chat1").put("ready", true).put("activeTurnId", ""))
            .put(new JSONObject().put("id", "chat2").put("ready", true).put("ownerPending", true))
            .put(new JSONObject().put("id", "chat12").put("ready", true).put("activeTurnId", "")));
        status.observeThreads(new JSONArray());
        assertTrue(status.completeBatch(first));
        assertTrue(status.merge(Map.of("chat0", true, "chat1", true, "chat2", true), 0));
        assertEquals(Set.of("chat2"), status.working.keySet());
        List<String> tail = status.next(List.of(), archives);
        assertEquals(List.of("chat12"), tail);
        assertTrue(status.completeBatch(tail));
        assertTrue(status.merge(Map.of("chat12", true), 80));
    }

    @Test public void restoredRowAfterIdleRoundStillRequiresTwoExplicitIdleResults() throws Exception {
        SidebarStatus status = new SidebarStatus();
        status.bind("pc");
        List<JSONObject> rows = catalog(2);
        archives.begin("pc", "chat1");
        status.applySnapshot(rows, archives);
        status.merge(Map.of("chat0", true, "chat1", true), 0);
        assertTrue(status.completeBatch(status.next(List.of(), archives)));
        status.merge(Map.of("chat0", false), 100);
        assertEquals(4000, status.delayAfterBatch(false, 100));
        assertTrue(status.completeBatch(status.next(List.of(), archives)));
        status.merge(Map.of("chat0", false), 4100);
        assertEquals(-1, status.delayAfterBatch(false, 4100));

        archives.finish("chat1");
        assertTrue(status.applySnapshot(rows, archives));
        List<String> resumed = status.next(List.of(), archives);
        assertTrue(resumed.contains("chat1"));
        assertTrue(status.completeBatch(resumed));
        assertFalse(status.merge(Map.of("chat1", false), 5000));
        assertEquals(4000, status.delayAfterBatch(false, 5000));
        List<String> check = status.next(List.of(), archives);
        assertEquals(List.of("chat1"), check);
        assertTrue(status.completeBatch(check));
        assertTrue(status.merge(Map.of("chat1", false), 9000));
        assertEquals(-1, status.delayAfterBatch(false, 9000));
    }

    @Test public void reorderAndUnrelatedArchivesDoNotRestartBatchesButNewLiveIdsAreSkipped() throws Exception {
        SidebarStatus status = new SidebarStatus();
        status.bind("pc");
        List<JSONObject> rows = catalog(16);
        status.applySnapshot(rows);
        assertEquals(12, status.next(List.of(), archives).size());
        java.util.Collections.reverse(rows);
        assertFalse(status.applySnapshot(rows));
        archives.begin("pc", "not-in-catalog");
        status.observeThreads(new JSONArray().put(new JSONObject().put("id", "chat12")
            .put("ready", true).put("activeTurnId", "live")));
        assertEquals(List.of("chat15", "chat13", "chat14"),
            status.next(List.of("outside", "chat12", "chat15"), archives));
        assertFalse(status.needsRefresh());
        status.beginRound();
        assertEquals("chat15", status.next(List.of(), archives).get(0));
    }

    @Test public void changedMembershipAndComputerInvalidateOutstandingBatches() throws Exception {
        SidebarStatus status = new SidebarStatus();
        status.bind("pc");
        status.applySnapshot(catalog(18));
        assertEquals(12, status.next(List.of(), archives).size());
        assertTrue(status.applySnapshot(catalog(2)));
        assertEquals(List.of("chat0", "chat1"), status.next(List.of("chat17"), archives));
        status.applySnapshot(catalog(18));
        status.next(List.of(), archives);
        archives.begin("pc", "chat0");
        status.bind("another");
        assertTrue(status.next(List.of("chat16"), archives).isEmpty());
        status.applySnapshot(catalog(1));
        assertEquals(List.of("chat0"), status.next(List.of(), archives));
    }
}
