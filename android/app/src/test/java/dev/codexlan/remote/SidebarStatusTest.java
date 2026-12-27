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

    @Test public void completedRoundDoesNotStartAnotherPollingRoundOnScroll() throws Exception {
        SidebarStatus status = new SidebarStatus();
        status.applySnapshot(catalog(1));
        assertEquals(1, status.next(List.of("chat0"), archives).size());
        assertFalse(status.needsRefresh());
        assertTrue(status.next(List.of("chat0"), archives).isEmpty());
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
