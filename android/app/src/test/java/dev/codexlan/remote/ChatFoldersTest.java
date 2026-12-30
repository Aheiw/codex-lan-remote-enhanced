package dev.codexlan.remote;

import static org.junit.Assert.*;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.Resources;
import android.util.DisplayMetrics;
import android.view.View;
import android.widget.TextView;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class ChatFoldersTest {
    private static final String PC = "a".repeat(64);
    private final SidebarStatus statuses = new SidebarStatus();
    private final List<JSONObject> rows = new ArrayList<>(List.of(new JSONObject()));
    private final List<String> expansionReads = new ArrayList<>();
    private RemoteApi owner;
    private BroadcastReceiver receiver;

    private ChatFolders drawer() throws Exception {
        SharedPreferences prefs = (SharedPreferences) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[]{SharedPreferences.class}, (proxy, method, args) -> switch (method.getName()) {
                case "getString", "getStringSet", "getLong" -> args[1];
                case "getBoolean" -> {
                    String key = (String) args[0];
                    if (key.startsWith(PC + ":")) expansionReads.add(key);
                    yield args[1];
                }
                case "contains" -> false;
                default -> throw new AssertionError(method);
            });
        Activity host = new Activity() {
            final Resources resources = new Resources(null, null, null) {
                @Override public DisplayMetrics getDisplayMetrics() { return new DisplayMetrics(); }
            };
            @Override public Resources getResources() { return resources; }
            @Override public SharedPreferences getSharedPreferences(String name, int mode) { return prefs; }
            @Override public Intent registerReceiver(BroadcastReceiver target, IntentFilter filter) {
                receiver = target;
                return null;
            }
        };
        owner = new RemoteApi("https://127.0.0.1", PC, "test");
        rows.get(0).put("id", "chat");
        WorkspacePicker picker = new WorkspacePicker(host, new UiKit(host, UiPalette.of(host)),
            new WorkspaceCatalog(), new JSONObject().put("computer", PC), ignored -> {}, (root, name) -> fail());
        TextView label = new TextView(host) {
            @Override public CharSequence getText() { return ""; }
        };
        ChatFolders folders = new ChatFolders(host, statuses, rows, picker, label, task -> fail(),
            () -> owner, PC, "", (id, approval) -> {}, ignored -> {}, null);
        folders.onAttachedToWindow();
        return folders;
    }

    private void broadcast() throws Exception {
        JSONObject previous = SessionService.latest;
        try {
            SessionService.latest = new JSONObject().put("computer", PC).put("online", true)
                .put("catalog", new JSONArray(rows)).put("threads", new JSONArray());
            receiver.onReceive(null, null);
        } finally {
            SessionService.latest = previous;
        }
    }

    @Test public void sameComputerReplacementInvalidatesOnlyTheOldBatch() throws Exception {
        drawer();
        List<String> pending = statuses.next(List.of(), SessionService.archives);
        broadcast();
        assertTrue(statuses.isPending(pending));
        owner = owner.readChannel();
        broadcast();
        assertFalse(statuses.completeBatch(pending));
        assertEquals(List.of("chat"), statuses.next(List.of(), SessionService.archives));
    }

    @Test public void resumeWithNewOwnerRechecksCompletedRoundWithoutClearingConfirmedWork() throws Exception {
        ChatFolders folders = drawer();
        assertTrue(statuses.completeBatch(statuses.next(List.of(), SessionService.archives)));
        statuses.merge(Map.of("chat", true), 0);
        folders.onWindowVisibilityChanged(View.VISIBLE);
        assertFalse(statuses.checking());
        folders.onWindowVisibilityChanged(View.GONE);
        owner = owner.readChannel();
        folders.onWindowVisibilityChanged(View.VISIBLE);
        assertTrue(statuses.needsRefresh());
        assertTrue(statuses.working.containsKey("chat"));
        assertEquals(List.of("chat"), statuses.next(List.of(), SessionService.archives));
    }

    @Test public void oldWindowAndBroadcastDoNotResetAnotherComputer() throws Exception {
        ChatFolders folders = drawer();
        statuses.bind("other");
        statuses.applySnapshot(rows);
        List<String> pending = statuses.next(List.of(), SessionService.archives);
        owner = owner.readChannel();
        folders.onWindowVisibilityChanged(View.VISIBLE);
        broadcast();
        assertTrue(statuses.completeBatch(pending));
    }

    @Test public void repeatedRefreshReadsEachIdOncePerStatusAndFolderScan() throws Exception {
        class CountingRow extends JSONObject {
            int idReads;

            @Override public String optString(String name) {
                if ("id".equals(name)) idReads++;
                return super.optString(name);
            }
        }
        CountingRow row = new CountingRow();
        rows.add(row.put("id", "other").put("ready", true).put("activeTurnId", "turn"));
        ChatFolders folders = drawer();
        assertTrue(statuses.working.containsKey("other"));

        row.idReads = 0;
        row.put("activeTurnId", "");
        folders.query("");
        assertEquals(2, row.idReads);
        assertFalse(statuses.working.containsKey("other"));
    }

    @Test public void repeatedRefreshReusesOnlyTheScopedKeyAndReadsExpansionAgain() throws Exception {
        ChatFolders folders = drawer();
        folders.query("");
        assertEquals(List.of(PC + ":chats", PC + ":chats"), expansionReads);
        assertSame(expansionReads.get(0), expansionReads.get(1));
        rows.get(0).put("groupId", "project:next").put("name", "Example");
        folders.query("example");
        assertEquals(2, expansionReads.size());
        folders.query("");
        assertEquals(PC + ":project:next", expansionReads.get(2));
        folders.showOverview(true);
        assertEquals(3, expansionReads.size());
        folders.showOverview(false);
        assertEquals(PC + ":project:next", expansionReads.get(3));
    }
}
