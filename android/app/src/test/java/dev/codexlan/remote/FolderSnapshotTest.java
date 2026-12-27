package dev.codexlan.remote;

import static org.junit.Assert.*;

import android.content.SharedPreferences;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class FolderSnapshotTest {
    private final Map<String, String> turns = new HashMap<>();
    private final List<String> reads = new ArrayList<>();
    private final SharedPreferences preferences = (SharedPreferences) Proxy.newProxyInstance(
        getClass().getClassLoader(), new Class<?>[]{SharedPreferences.class}, (proxy, method, args) -> {
            if (!method.getName().equals("getString")) throw new AssertionError(method);
            reads.add((String) args[0]);
            return turns.getOrDefault(args[0], (String) args[1]);
        });
    private final FolderSnapshot snapshot = new FolderSnapshot("pc", preferences);
    private final PendingArchives archives = new PendingArchives();
    private final Map<String, Boolean> working = new HashMap<>();

    private boolean update(List<JSONObject> rows) {
        FolderSnapshot.Filter filter = new FolderSnapshot.Filter("", "a", archives.label("pc"), "", true);
        return snapshot.update(rows, filter, archives, row -> ConversationStatus.working(row, "a", working));
    }

    @Test public void sameProjectionRereadsWorkingAndUnreadIncludingTurnReplacement() throws Exception {
        ChatCatalog.Cache cache = new ChatCatalog.Cache();
        JSONObject state = new JSONObject().put("catalog", new JSONArray("[{id:'a'},{id:'b'}]"));
        List<JSONObject> rows = cache.rows(state);
        assertTrue(update(rows));
        assertSame(rows, cache.rows(state));
        assertFalse(update(rows));
        assertSame(reads.get(1), reads.get(3));
        assertEquals(List.of("pc:a", "pc:b", "pc:a", "pc:b"), reads);

        working.put("b", true);
        assertTrue(update(rows));
        turns.put("other:b", "unrelated");
        assertFalse(update(rows));
        turns.put("pc:b", "first");
        assertTrue(update(rows));
        turns.put("pc:b", "second");
        assertTrue(update(rows));
        working.clear();
        assertTrue(update(rows));
        turns.clear();
        assertTrue(update(rows));
        assertFalse(update(rows));
    }

    @Test public void sameArchiveCountStillTracksWhichRowIsHiddenAndRestored() throws Exception {
        List<JSONObject> rows = List.of(new JSONObject().put("id", "a"), new JSONObject().put("id", "b"));
        archives.begin("pc", "a");
        assertTrue(update(rows));
        assertEquals("chats", snapshot.selectedGroup());
        assertEquals(List.of("pc:b"), reads);
        turns.put("pc:a", "hidden");
        assertFalse(update(rows));
        archives.finish("a");
        archives.begin("pc", "b");
        assertTrue(update(rows));
        assertFalse(update(rows));
        archives.clear();
        assertTrue(update(rows));
        archives.begin("other", "a");
        assertFalse(update(rows));
        turns.remove("pc:a");
        assertTrue(update(rows));
    }

    @Test public void sameRowEditsAndOrderChangesDoNotReuseStaleFields() throws Exception {
        JSONObject a = new JSONObject().put("id", "a").put("name", "ab").put("groupId", "c");
        List<JSONObject> rows = new ArrayList<>(List.of(a, new JSONObject().put("id", "b")));
        assertTrue(update(rows));
        // Adjacent fields have the same concatenated text but different meanings.
        a.put("name", "a").put("groupId", "bc");
        assertTrue(update(rows));
        assertEquals("bc", snapshot.selectedGroup());
        for (String field : List.of("name", "groupId", "groupName", "workspaceId", "activeTurnId", "runtimeStatus")) {
            a.put(field, "updated");
            assertTrue(field, update(rows));
        }
        for (String field : List.of("pinned", "projectPinned", "ready", "historyPending", "metadataOnly")) {
            a.put(field, true);
            assertTrue(field, update(rows));
        }
        for (String field : List.of("groupOrder", "order")) {
            a.put(field, 2);
            assertTrue(field, update(rows));
        }
        rows.set(0, MobileState.copyFields(a));
        assertFalse(update(rows));
        Collections.swap(rows, 0, 1);
        assertTrue(update(rows));
        rows.remove(1);
        assertTrue(update(rows));
        assertEquals("", snapshot.selectedGroup());
        assertFalse(update(rows));
        rows.clear();
        assertTrue(update(rows));
        assertFalse(update(rows));
    }

    @Test public void filtersAndExplicitInvalidationStillRefreshWithNoVisibleRows() throws Exception {
        List<JSONObject> rows = List.of(new JSONObject().put("id", "a").put("workspaceId", "p").put("groupId", "project:p"));
        for (FolderSnapshot.Filter filter : List.of(
                new FolderSnapshot.Filter("", "a", "", "q", true),
                new FolderSnapshot.Filter("", "a", "", "q", false),
                new FolderSnapshot.Filter("", "a", "", "r", false),
                new FolderSnapshot.Filter("find", "a", "", "r", false),
                new FolderSnapshot.Filter("find", "a", "pending", "r", false),
                new FolderSnapshot.Filter("find", "b", "pending", "r", false))) {
            assertTrue(snapshot.update(rows, filter, archives, row -> false));
            assertFalse(snapshot.update(rows, filter, archives, row -> false));
            assertEquals(filter.selected().equals("a") ? "project:p" : "", snapshot.selectedGroup());
        }
        assertTrue(reads.isEmpty());
        assertTrue(update(rows));
        snapshot.invalidate();
        assertTrue(update(rows));
        assertFalse(update(rows));
    }

    @Test public void emptyIdentifiersNeverReadAnUnscopedMark() throws Exception {
        FolderSnapshot.Filter filter = new FolderSnapshot.Filter("", "", "", "", false);
        FolderSnapshot unbound = new FolderSnapshot("", preferences);
        assertTrue(unbound.update(List.of(new JSONObject().put("id", "a")), filter, archives, row -> false));
        assertTrue(update(List.of(new JSONObject().put("id", ""))));
        assertTrue(reads.isEmpty());
    }

    @Test public void indicatorRefreshReusesGroupsUntilTheProjectedObjectsChange() throws Exception {
        List<JSONObject> rows = new ArrayList<>(List.of(new JSONObject().put("id", "b")));
        assertTrue(update(rows));
        assertTrue(snapshot.needsGrouping());
        snapshot.grouped();
        working.put("b", true);
        assertTrue(update(rows));
        assertFalse(snapshot.needsGrouping());
        turns.put("pc:b", "turn");
        assertTrue(update(rows));
        assertFalse(snapshot.needsGrouping());

        rows.set(0, MobileState.copyFields(rows.get(0)));
        assertFalse(update(rows));
        assertTrue(snapshot.needsGrouping());
        assertFalse(update(rows));
        turns.clear();
        assertTrue(update(rows));
        assertTrue(snapshot.needsGrouping());
        snapshot.grouped();
        working.clear();
        assertTrue(update(rows));
        assertFalse(snapshot.needsGrouping());
    }

    @Test public void archiveSwapAndFilterChangesInvalidateGroupsEvenWhenCountIsStable() throws Exception {
        List<JSONObject> rows = List.of(new JSONObject().put("id", "a"), new JSONObject().put("id", "b"));
        archives.begin("pc", "a");
        assertTrue(update(rows));
        snapshot.grouped();
        archives.finish("a");
        archives.begin("pc", "b");
        assertTrue(update(rows));
        assertTrue(snapshot.needsGrouping());
        snapshot.grouped();
        FolderSnapshot.Filter search = new FolderSnapshot.Filter("find", "a", archives.label("pc"), "", true);
        assertTrue(snapshot.update(rows, search, archives, row -> false));
        assertTrue(snapshot.needsGrouping());
        snapshot.grouped();
        snapshot.invalidate();
        assertTrue(snapshot.update(rows, search, archives, row -> false));
        assertTrue(snapshot.needsGrouping());
    }

    @Test public void groupDefaultsAndInPlaceEditsCannotLeaveStaleHeaders() throws Exception {
        JSONObject row = new JSONObject().put("id", "a");
        List<JSONObject> rows = List.of(row);
        assertTrue(update(rows));
        for (String field : List.of("groupId", "groupName", "name")) {
            snapshot.grouped();
            row.put(field, "");
            assertTrue(field, update(rows));
            assertTrue(field, snapshot.needsGrouping());
        }
        snapshot.grouped();
        row.put("projectPinned", true);
        working.put("a", true);
        assertTrue(update(rows));
        assertTrue(snapshot.needsGrouping());
        assertFalse(update(rows));
        assertTrue(snapshot.needsGrouping());
    }
}
