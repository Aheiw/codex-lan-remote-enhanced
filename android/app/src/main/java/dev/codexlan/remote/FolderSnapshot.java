package dev.codexlan.remote;

import android.content.SharedPreferences;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;
import org.json.JSONObject;

/** Last ordered drawer inputs. Keep field boundaries without serializing the whole catalog. */
final class FolderSnapshot {
    record Filter(String query, String selected, String progress, String workspace, boolean canCreate) {}

    private static final class Row {
        private static final String[] TEXT = {"name", "groupId", "workspaceId", "groupName", "activeTurnId", "runtimeStatus"};
        private static final String[] FLAGS = {"pinned", "projectPinned", "ready", "historyPending", "metadataOnly"};
        private final String[] text = new String[TEXT.length];
        private final boolean[] flags = new boolean[FLAGS.length];
        private final String id;
        private final String unreadKey;
        private JSONObject source;
        private String unread;
        private int groupOrder, order;
        private boolean working;

        Row(String computer, String id) {
            this.id = id;
            unreadKey = ConversationUnread.key(computer, id);
        }

        boolean updateIndicators(boolean running, SharedPreferences preferences) {
            String turn = ConversationUnread.turnId(preferences, unreadKey);
            boolean changed = working != running || !turn.equals(unread);
            working = running;
            unread = turn;
            return changed;
        }

        boolean updateFields(JSONObject row) {
            int nextGroupOrder = row.optInt("groupOrder"), nextOrder = row.optInt("order");
            boolean changed = groupOrder != nextGroupOrder || order != nextOrder;
            groupOrder = nextGroupOrder;
            order = nextOrder;
            for (int i = 0; i < TEXT.length; i++) {
                // Missing group fields have display defaults distinct from explicit empty strings.
                String value = row.optString(TEXT[i], null);
                changed |= !Objects.equals(value, text[i]);
                text[i] = value;
            }
            for (int i = 0; i < FLAGS.length; i++) {
                boolean value = row.optBoolean(FLAGS[i]);
                changed |= value != flags[i];
                flags[i] = value;
            }
            return changed;
        }
    }

    private final String computer;
    private final SharedPreferences unread;
    private final ArrayList<Row> rows = new ArrayList<>();
    private Filter last;
    private String selectedGroup = "";
    private boolean needsGrouping = true;

    FolderSnapshot(String computer, SharedPreferences unread) {
        this.computer = computer;
        this.unread = unread;
    }

    void invalidate() {
        last = null;
        needsGrouping = true;
    }

    boolean needsGrouping() { return last == null || needsGrouping; }
    void grouped() { needsGrouping = false; }
    String selectedGroup() { return selectedGroup; }

    boolean update(List<JSONObject> source, Filter next, PendingArchives archives, Predicate<JSONObject> working) {
        boolean fieldsChanged = !next.equals(last);
        boolean indicatorsChanged = false;
        last = null; // A failed scan must not leave a partially updated snapshot valid.
        selectedGroup = "";
        int count = 0;
        for (JSONObject row : source) {
            String id = row.optString("id");
            if (next.selected.equals(id)) selectedGroup = row.optString("groupId", "chats");
            if (!next.workspace.isEmpty() && !next.workspace.equals(row.optString("workspaceId"))) continue;
            if (archives.hides(computer, id)) continue;

            Row entry = count < rows.size() ? rows.get(count) : null;
            if (entry == null || !entry.id.equals(id)) {
                entry = new Row(computer, id);
                if (count == rows.size()) rows.add(entry);
                else rows.set(count, entry);
                fieldsChanged = true;
            }
            // Equal replacement rows need no notification, but the next refresh must bind the new objects.
            if (entry.source != row) {
                entry.source = row;
                needsGrouping = true;
            }
            // Even after a change, consume the complete scan for the next broadcast.
            fieldsChanged |= entry.updateFields(row);
            indicatorsChanged |= entry.updateIndicators(working.test(row), unread);
            count++;
        }
        if (count < rows.size()) {
            rows.subList(count, rows.size()).clear();
            fieldsChanged = true;
        }
        last = next;
        needsGrouping |= fieldsChanged;
        return fieldsChanged || indicatorsChanged;
    }
}
