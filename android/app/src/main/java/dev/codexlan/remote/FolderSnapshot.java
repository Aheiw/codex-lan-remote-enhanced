package dev.codexlan.remote;

import android.content.SharedPreferences;
import dev.codexlan.remote.ConversationStatus.Task;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;
import org.json.JSONObject;

/** Last ordered drawer inputs. Keep field boundaries without serializing the whole catalog. */
final class FolderSnapshot {
    record Filter(String query, String selected, String progress, String workspace, boolean canCreate) {}

    @FunctionalInterface
    interface Working {
        boolean test(JSONObject row, String id, boolean selected);
    }

    private static final class Row {
        private static final String[] TEXT = {"name", "groupId", "workspaceId", "groupName", "activeTurnId", "runtimeStatus", "taskSignal"};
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
    private boolean unreadChanged, taskGroupChanged;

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

    boolean canPatchWorking(boolean overview) {
        return !needsGrouping() && !unreadChanged && !(overview && taskGroupChanged);
    }

    // Use the same ordered, workspace- and archive-filtered scan for grouping and change detection.
    void collectGroups(Map<String, List<JSONObject>> groups, boolean overview, Predicate<JSONObject> matches) {
        if (last == null) throw new IllegalStateException("Incomplete folder snapshot");
        groups.clear();
        Map<Task, List<JSONObject>> tasks = overview ? new EnumMap<>(Task.class) : null;
        for (Row entry : rows) {
            JSONObject row = entry.source;
            if (!matches.test(row)) continue;
            if (overview) {
                Task task = ConversationStatus.task(row, entry.working, !entry.unread.isEmpty());
                if (task != Task.NONE) tasks.computeIfAbsent(task, ignored -> new ArrayList<>()).add(row);
            } else {
                groups.computeIfAbsent(row.optString("groupId", "chats"), ignored -> new ArrayList<>()).add(row);
            }
        }
        if (overview) tasks.forEach((task, members) -> groups.put(task.label, members));
    }

    boolean update(List<JSONObject> source, Filter next, PendingArchives archives, Predicate<JSONObject> working) {
        return updateWithIds(source, next, archives, (row, id, selected) -> working.test(row));
    }

    boolean updateWithIds(List<JSONObject> source, Filter next, PendingArchives archives, Working working) {
        boolean fieldsChanged = !next.equals(last);
        boolean workingChanged = false;
        unreadChanged = taskGroupChanged = false;
        last = null; // A failed scan must not leave a partially updated snapshot valid.
        selectedGroup = "";
        Row displaced = null;
        int count = 0;
        for (JSONObject row : source) {
            String id = row.optString("id");
            boolean selected = next.selected.equals(id);
            if (selected) selectedGroup = row.optString("groupId", "chats");
            if (!next.workspace.isEmpty() && !next.workspace.equals(row.optString("workspaceId"))) continue;
            if (archives.hides(computer, id)) continue;

            Row entry = count < rows.size() ? rows.get(count) : null;
            if (entry == null || !entry.id.equals(id)) {
                // After an insertion, carry the displaced row forward one slot at a time.
                if (displaced != null && displaced.id.equals(id)) {
                    Row match = displaced;
                    displaced = entry;
                    entry = match;
                } else if (count + 1 < rows.size() && rows.get(count + 1).id.equals(id)) {
                    // After a removal, swap the following row forward so each slot stays distinct.
                    entry = rows.set(count + 1, entry);
                } else {
                    displaced = entry;
                    entry = new Row(computer, id);
                }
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
            String turn = ConversationUnread.turnId(unread, entry.unreadKey);
            if (!turn.equals(entry.unread)) {
                entry.unread = turn;
                unreadChanged = true;
            }
            boolean running = working.test(row, id, selected);
            if (entry.working != running) {
                entry.working = running;
                workingChanged = true;
                // Approval and question groups take precedence over the working bit.
                if (!taskGroupChanged && ConversationStatus.task(row, true, false) == Task.RUNNING) {
                    taskGroupChanged = true;
                }
            }
            count++;
        }
        if (count < rows.size()) {
            rows.subList(count, rows.size()).clear();
            fieldsChanged = true;
        }
        last = next;
        needsGrouping |= fieldsChanged;
        return fieldsChanged || workingChanged || unreadChanged;
    }
}
