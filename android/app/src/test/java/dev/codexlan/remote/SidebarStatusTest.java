package dev.codexlan.remote;

import static org.junit.Assert.*;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONObject;
import org.junit.Test;

public class SidebarStatusTest {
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

    @Test public void mergeIsIncrementalAndIdleIsImmediate() {
        SidebarStatus status = new SidebarStatus();
        assertTrue(status.merge(Map.of("a", true), 0));
        assertTrue(status.merge(Map.of("b", true), 1000));
        assertFalse(status.merge(Map.of(), 3000));
        assertEquals(Set.of("a","b"), status.working.keySet());
        assertFalse(status.merge(Map.of("a", false), 4000));
        assertEquals(Set.of("a","b"), status.working.keySet());
        assertTrue(status.merge(Map.of(), 16000));
        assertEquals(Set.of("b"), status.working.keySet());
        status.merge(Map.of("b", true), 17000);
        status.clear();
        assertFalse(status.merge(Map.of(), 18000));
        assertTrue(status.working.isEmpty());
    }

    @Test public void incompleteSnapshotsKeepWorkingUntilAnExplicitIdleSnapshot() throws Exception {
        SidebarStatus status = new SidebarStatus();
        status.applySnapshot(List.of(new JSONObject()
            .put("id", "chat").put("ready", true).put("activeTurnId", "turn-1")), 0);
        assertEquals(Set.of("chat"), status.working.keySet());

        // A metadata-only/partial row must not make the sidebar flicker idle.
        status.applySnapshot(List.of(new JSONObject().put("id", "chat").put("ready", false)), 1000);
        assertEquals(Set.of("chat"), status.working.keySet());

        status.applySnapshot(List.of(new JSONObject()
            .put("id", "chat").put("ready", true).put("activeTurnId", "")), 2000);
        assertTrue(status.working.isEmpty());
    }

    @Test public void completedRoundDoesNotStartAnotherPollingRoundOnScroll() {
        SidebarStatus status = new SidebarStatus();
        assertEquals(1, status.next(List.of("chat"), List.of("chat")).size());
        assertFalse(status.needsRefresh());
        assertTrue(status.next(List.of("chat"), List.of("chat")).isEmpty());
    }
}
