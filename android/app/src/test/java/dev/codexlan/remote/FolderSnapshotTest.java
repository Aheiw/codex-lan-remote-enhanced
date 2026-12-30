package dev.codexlan.remote;

import static org.junit.Assert.*;

import android.content.SharedPreferences;
import dev.codexlan.remote.ConversationStatus.Task;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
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

    private void assertFullRefresh() {
        assertFalse(snapshot.canPatchWorking(false));
        assertFalse(snapshot.canPatchWorking(true));
    }

    @Test public void overviewKeepsRequestPriorityAndCatalogOrderWithoutReadingIndicatorsTwice() throws Exception {
        JSONObject a = new JSONObject("{id:'a',taskSignal:'ANSWER'}"), b = new JSONObject("{id:'b',taskSignal:'ANSWER'}");
        JSONObject running = new JSONObject("{id:'running'}"), done = new JSONObject("{id:'done'}");
        List<JSONObject> rows = List.of(new JSONObject("{id:'f',taskSignal:'FAILED'}"), a, running,
            new JSONObject("{id:'idle'}"), b, new JSONObject("{id:'request',taskSignal:'APPROVAL'}"), done);
        Map<String, List<JSONObject>> groups = new LinkedHashMap<>();
        working.put("running", true);
        working.put("b", true);
        turns.put("pc:done", "turn");
        assertTrue(update(rows));
        snapshot.collectGroups(groups, true, row -> true);
        assertEquals(List.of(Task.APPROVAL.label, Task.ANSWER.label, Task.RUNNING.label,
            Task.FAILED.label, Task.UNREAD.label), new ArrayList<>(groups.keySet()));
        assertEquals(List.of(a, b), groups.get(Task.ANSWER.label));
        assertEquals(List.of(running), groups.get(Task.RUNNING.label));
        assertEquals(List.of(done), groups.get(Task.UNREAD.label));
        assertEquals(rows.size(), reads.size());

        working.clear();
        turns.clear();
        turns.put("pc:running", "new");
        archives.begin("pc", "request");
        assertTrue(update(rows));
        snapshot.collectGroups(groups, true, row -> row != a);
        assertEquals(List.of(Task.ANSWER.label, Task.FAILED.label, Task.UNREAD.label), new ArrayList<>(groups.keySet()));
        assertEquals(List.of(b), groups.get(Task.ANSWER.label));
        assertEquals(List.of(running), groups.get(Task.UNREAD.label));
        assertEquals(2 * rows.size() - 1, reads.size());
    }

    @Test public void ordinaryGroupsUseCurrentObjectsAfterWorkspaceArchiveAndSearchFilters() throws Exception {
        JSONObject a = new JSONObject("{id:'a',workspaceId:'p',groupId:'pin'}");
        JSONObject b = new JSONObject("{id:'b',workspaceId:'p'}");
        List<JSONObject> rows = new ArrayList<>(List.of(a, b, new JSONObject("{id:'c',workspaceId:'q'}"),
            new JSONObject("{id:'d',workspaceId:'p'}"), new JSONObject("{id:'e',workspaceId:'p'}")));
        archives.begin("pc", "d");
        FolderSnapshot.Filter filter = new FolderSnapshot.Filter("find", "a", archives.label("pc"), "p", true);
        Map<String, List<JSONObject>> groups = new LinkedHashMap<>();
        assertTrue(snapshot.update(rows, filter, archives, row -> false));
        snapshot.collectGroups(groups, false, row -> !"e".equals(row.optString("id")));
        assertEquals(List.of("pin", "chats"), new ArrayList<>(groups.keySet()));
        assertEquals(List.of(a), groups.get("pin"));
        assertEquals(List.of(b), groups.get("chats"));
        snapshot.grouped();
        rows.set(1, MobileState.copyFields(b));
        assertFalse(snapshot.update(rows, filter, archives, row -> false));
        assertFullRefresh();
        snapshot.collectGroups(groups, false, row -> !"e".equals(row.optString("id")));
        assertSame(rows.get(1), groups.get("chats").get(0));
    }

    @Test public void requestGroupsStayPutWhenOnlyWorkingChanges() throws Exception {
        JSONObject approval = new JSONObject().put("id", "b").put("taskSignal", "APPROVAL");
        JSONObject question = new JSONObject().put("id", "c").put("taskSignal", "ANSWER");
        List<JSONObject> rows = List.of(approval, question);
        turns.put("pc:c", "turn");
        assertTrue(update(rows));
        assertFullRefresh();
        snapshot.grouped();

        for (String id : List.of("b", "c")) {
            for (boolean running : List.of(true, false)) {
                working.put(id, running);
                assertTrue(update(rows));
                assertTrue(snapshot.canPatchWorking(false));
                assertTrue(snapshot.canPatchWorking(true));
            }
        }
        question.put("taskSignal", "APPROVAL");
        working.put("c", true);
        assertTrue(update(rows));
        assertFullRefresh();
    }

    @Test public void overviewRegroupsOnBothEdgesEvenWithHigherPriorityChangesInTheBatch() throws Exception {
        List<JSONObject> rows = List.of(
            new JSONObject().put("id", "b").put("taskSignal", "ANSWER"),
            new JSONObject().put("id", "idle"),
            new JSONObject().put("id", "failed").put("taskSignal", "FAILED"),
            new JSONObject().put("id", "unread"));
        turns.put("pc:unread", "turn");
        assertTrue(update(rows));
        snapshot.grouped();
        for (String id : List.of("idle", "failed", "unread")) {
            for (boolean running : List.of(true, false)) {
                working.put("b", running);
                working.put(id, running);
                assertTrue(update(rows));
                assertTrue(id, snapshot.canPatchWorking(false));
                assertFalse(id, snapshot.canPatchWorking(true));
                snapshot.grouped();
            }
        }
    }

    @Test public void unreadReplacementOrRemovalInSameBatchForcesRebindOnlyForThatScan() throws Exception {
        List<JSONObject> rows = List.of(new JSONObject().put("id", "b").put("taskSignal", "APPROVAL"),
            new JSONObject().put("id", "c"));
        turns.put("pc:c", "first");
        assertTrue(update(rows));
        snapshot.grouped();
        turns.put("pc:c", "second");
        working.put("b", true);
        assertTrue(update(rows));
        assertFalse(snapshot.needsGrouping());
        assertFullRefresh();

        turns.put("other:c", "third");
        working.clear();
        assertTrue(update(rows));
        assertTrue(snapshot.canPatchWorking(false));
        assertTrue(snapshot.canPatchWorking(true));
        turns.remove("pc:c");
        working.put("b", true);
        assertTrue(update(rows));
        assertFullRefresh();
    }

    @Test public void excludedWorkspaceAndArchivedRowsDoNotInvalidateVisibleIndicators() throws Exception {
        List<JSONObject> rows = List.of(new JSONObject().put("id", "a").put("workspaceId", "p"),
            new JSONObject().put("id", "b").put("workspaceId", "q"),
            new JSONObject().put("id", "c").put("workspaceId", "p"));
        archives.begin("pc", "c");
        FolderSnapshot.Filter filter = new FolderSnapshot.Filter("", "a", archives.label("pc"), "p", true);
        assertTrue(snapshot.update(rows, filter, archives, row -> false));
        snapshot.grouped();
        turns.put("pc:b", "turn");
        turns.put("pc:c", "turn");
        assertFalse(snapshot.update(rows, filter, archives, row -> !"a".equals(row.optString("id"))));
        assertTrue(snapshot.canPatchWorking(false));
        assertEquals(List.of("pc:a", "pc:a"), reads);
        assertTrue(update(rows));
        assertFullRefresh();
    }

    @Test public void interruptedScanNeverAuthorizesPartialBinding() throws Exception {
        List<JSONObject> rows = List.of(new JSONObject().put("id", "a"), new JSONObject().put("id", "b"));
        assertTrue(update(rows));
        snapshot.grouped();
        FolderSnapshot.Filter filter = new FolderSnapshot.Filter("", "a", "", "", true);
        assertThrows(IllegalStateException.class, () -> snapshot.update(rows, filter, archives, row -> {
            if ("b".equals(row.optString("id"))) throw new IllegalStateException();
            return true;
        }));
        assertFullRefresh();
        assertThrows(IllegalStateException.class, () -> snapshot.collectGroups(new LinkedHashMap<>(), true, row -> true));
        assertTrue(update(rows));
        assertFullRefresh();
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

    @Test public void hidingAndRestoringTheFirstRowMovesUnreadKeysButRereadsEachTurn() throws Exception {
        JSONObject a = new JSONObject().put("id", "a");
        JSONObject b = new JSONObject().put("id", "b");
        JSONObject c = new JSONObject().put("id", "c");
        List<JSONObject> rows = List.of(a, b, c);
        Map<String, List<JSONObject>> groups = new LinkedHashMap<>();
        turns.put("pc:c", "first");
        assertTrue(update(rows));
        snapshot.grouped();
        String bKey = reads.get(1), cKey = reads.get(2);

        archives.begin("pc", "a");
        turns.clear();
        turns.put("pc:b", "second");
        reads.clear();
        assertTrue(update(rows));
        assertFullRefresh();
        assertEquals(List.of("pc:b", "pc:c"), reads);
        assertSame(bKey, reads.get(0));
        assertSame(cKey, reads.get(1));
        snapshot.collectGroups(groups, true, row -> true);
        assertEquals(List.of(b), groups.get(Task.UNREAD.label));
        snapshot.grouped();

        archives.finish("a");
        working.put("b", true);
        turns.put("pc:c", "third");
        reads.clear();
        assertTrue(update(rows));
        assertFullRefresh();
        assertEquals(List.of("pc:a", "pc:b", "pc:c"), reads);
        assertSame(bKey, reads.get(1));
        assertSame(cKey, reads.get(2));
        snapshot.collectGroups(groups, true, row -> true);
        assertEquals(List.of(b), groups.get(Task.RUNNING.label));
        assertEquals(List.of(c), groups.get(Task.UNREAD.label));
        snapshot.grouped();
        assertFalse(update(rows));
    }

    @Test public void sameRowEditsAndOrderChangesDoNotReuseStaleFields() throws Exception {
        JSONObject a = new JSONObject().put("id", "a").put("name", "ab").put("groupId", "c");
        List<JSONObject> rows = new ArrayList<>(List.of(a, new JSONObject().put("id", "b")));
        assertTrue(update(rows));
        // Adjacent fields have the same concatenated text but different meanings.
        a.put("name", "a").put("groupId", "bc");
        assertTrue(update(rows));
        assertEquals("bc", snapshot.selectedGroup());
        for (String field : List.of("name", "groupId", "groupName", "workspaceId", "activeTurnId", "runtimeStatus", "taskSignal")) {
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
        assertFullRefresh();
        assertFalse(update(rows));
        assertFullRefresh();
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
        assertFullRefresh();
        snapshot.grouped();
        FolderSnapshot.Filter search = new FolderSnapshot.Filter("find", "a", archives.label("pc"), "", true);
        assertTrue(snapshot.update(rows, search, archives, row -> false));
        assertTrue(snapshot.needsGrouping());
        assertFullRefresh();
        snapshot.grouped();
        snapshot.invalidate();
        assertFullRefresh();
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
