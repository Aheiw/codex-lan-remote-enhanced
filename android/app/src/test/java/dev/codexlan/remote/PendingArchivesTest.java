package dev.codexlan.remote;

import static org.junit.Assert.*;
import java.util.HashSet;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class PendingArchivesTest {
    private final PendingArchives pending = new PendingArchives();

    @Test public void repeatedTapAndOtherComputerCannotAffectPendingRow() {
        assertTrue(pending.begin("pc", "a"));
        assertFalse(pending.begin("pc", "a"));
        assertTrue(pending.hides("pc", "a"));
        assertFalse(pending.hides("other", "a"));
        assertEquals("", pending.label("other"));
        assertFalse(pending.begin("pc", ""));
        pending.clear();
        assertTrue(pending.begin("other", "a"));
    }

    @Test public void hiddenSnapshotIsReusedOnlyForTheSameCatalogIntersection() {
        Set<String> catalog = new HashSet<>(Set.of("a", "b"));
        pending.begin("pc", "a");
        pending.begin("pc", "c");
        Set<String> first = pending.hiddenIn("pc", catalog, Set.of());
        assertEquals(Set.of("a"), first);
        pending.begin("pc", "outside");
        assertSame(first, pending.hiddenIn("pc", catalog, first));

        catalog.remove("a");
        catalog.add("c");
        Set<String> next = pending.hiddenIn("pc", catalog, first);
        assertEquals(Set.of("c"), next);
        assertEquals(Set.of("a"), first);
        assertTrue(pending.hiddenIn("other", catalog, next).isEmpty());
        pending.finish("c");
        assertTrue(pending.hiddenIn("pc", catalog, next).isEmpty());
        assertEquals(Set.of("c"), next);
    }

    @Test public void failedRequestRestoresRowWithoutChangingCatalogOrSelection() throws Exception {
        JSONObject state = new JSONObject().put("selectedThreadId", "a")
            .put("catalog", new JSONArray("[{id:'a'},{id:'b'}]"));
        pending.begin("pc", "a");
        pending.begin("pc", "b");
        assertTrue(pending.label("pc").contains("2"));
        assertTrue(pending.hides("pc", ChatCatalog.rows(state).get(0).getString("id")));
        pending.finish("a");
        assertFalse(pending.hides("pc", "a"));
        assertEquals("a", state.getString("selectedThreadId"));
        assertTrue(pending.hides("pc", "b"));
        assertEquals("归档中…", pending.label("pc"));
        state = MobileState.removeThread(state, "b");
        pending.finish("b");
        assertEquals("", pending.label("pc"));
        assertEquals(1, ChatCatalog.rows(state).size());
        assertEquals("a", state.getString("selectedThreadId"));
    }
}
