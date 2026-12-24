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
            assertTrue(status.next(List.of("pinned","current"), List.of("pinned")).isEmpty());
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
        assertEquals(List.of("pinned"),status.next(List.of("pinned"), List.of("pinned")));
        row.put("ownerWorking",true);
        status.applySnapshot(List.of(row));
        assertFalse(status.merge(Map.of("pinned",false), 22000));
        assertTrue(status.working.containsKey("pinned"));
    }

    @Test public void scrollingAndCollapsedGroupsCannotStarveOffscreenChats() {
        List<String> catalog = new ArrayList<>();
        for (int i = 0; i < 73; i++) catalog.add("chat" + i);
        SidebarStatus status = new SidebarStatus();
        Set<String> seen = new HashSet<>();
        List<String> batch = status.next(catalog, List.of("chat61"));
        assertEquals("chat61", batch.get(0));
        while (true) {
            assertTrue(batch.size() > 0 && batch.size() <= 32);
            for (String id : batch) assertTrue(seen.add(id));
            if (!status.more()) break;
            batch = status.next(catalog, seen.size() < 30 ? List.of("chat72") : List.of());
        }
        assertEquals(new HashSet<>(catalog), seen);
        assertTrue(status.next(catalog, List.of("chat72")).isEmpty());
    }

    @Test public void onlyExplicitSecondIdleClearsUnsubscribedChat() {
        SidebarStatus status = new SidebarStatus();
        List<String> catalog=List.of("a","b");
        status.next(catalog,catalog);
        assertTrue(status.merge(Map.of("a", true), 0));
        assertTrue(status.merge(Map.of("b", true), 1000));
        assertFalse(status.merge(Map.of(), 3000));
        assertEquals(Set.of("a","b"), status.working.keySet());
        assertFalse(status.merge(Map.of("a", false), 4000));
        assertEquals(Set.of("a","b"), status.working.keySet());
        assertEquals(4000,status.queueIdleCheck(4000));
        assertEquals(List.of("a"),status.next(catalog,catalog));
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

    @Test public void completedRoundDoesNotStartAnotherPollingRoundOnScroll() {
        SidebarStatus status = new SidebarStatus();
        assertEquals(1, status.next(List.of("chat"), List.of("chat")).size());
        assertFalse(status.needsRefresh());
        assertTrue(status.next(List.of("chat"), List.of("chat")).isEmpty());
    }
}
