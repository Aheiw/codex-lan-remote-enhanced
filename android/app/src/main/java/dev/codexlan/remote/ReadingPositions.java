package dev.codexlan.remote;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/** Adapter IDs are local to one binding. Only stable row keys survive chat switches. */
final class ReadingPositions {
    record Chat(String computer, String id) {}
    record Mark(String key, int position, int offset, int pages) {
        int find(List<ChatRows.Row> rows) {
            for (int i = 0; i < rows.size(); i++) if (key.equals(rows.get(i).key)) return i;
            return -1;
        }
    }

    record Jump(int position, int offset) {
        static final Jump OLDER = new Jump(-1, 0);
    }

    /** Navigation belongs to a selection, including the wait for its first real rows. */
    static final class Restore {
        private final Chat chat;
        private Mark mark;
        private boolean approval;

        private Restore(Chat chat, Mark mark) {
            this.chat = chat;
            this.mark = mark;
        }

        boolean matches(String computer, String id) {
            return chat.computer.equals(computer) && chat.id.equals(id);
        }

        boolean pending() { return approval || mark != null; }
        void reviewApproval() { approval = true; }
        void cancel() { approval = false; mark = null; }

        private static boolean waiting(JSONObject thread) {
            return !thread.optBoolean("ready") || thread.optBoolean("metadataOnly")
                || thread.optBoolean("historyPending") || thread.optBoolean("ownerPending");
        }

        boolean preserveBeforeReplacement(JSONObject next) {
            return !pending() && (next == null || chat.id.equals(next.optString("id")) && waiting(next));
        }

        Jump resolve(List<ChatRows.Row> rows, JSONObject rendered, int renderedPages,
                JSONObject current, int pages, boolean end) {
            if (!pending() || !chat.id.equals(rendered.optString("id")) || !chat.id.equals(current.optString("id"))
                    || renderedPages != pages || waiting(rendered) || waiting(current)) return null;
            if (approval) {
                JSONArray requests = current.optJSONArray("approvals");
                for (int i = 0; requests != null && i < requests.length(); i++) {
                    JSONObject request = requests.optJSONObject(i);
                    if (request == null || request.optBoolean("submitting")) continue;
                    for (int j = 0; j < rows.size(); j++) {
                        ChatRows.Row row = rows.get(j);
                        if ("approval".equals(row.type) && !row.data.optBoolean("submitting")
                                && request.optString("id").equals(row.data.optString("id"))
                                && request.optString("turnId").equals(row.data.optString("turnId"))) {
                            cancel();
                            return new Jump(j, 0);
                        }
                    }
                    return null; // A newer request has not reached the adapter yet.
                }
                approval = false;
            }
            if (mark == null) return null;
            int position = mark.find(rows);
            if (position < 0) {
                if (!MobileState.terminalStatusReady(rendered) || !MobileState.terminalStatusReady(current)
                        || rendered.optBoolean("historyPartial") != current.optBoolean("historyPartial")) return null;
                if (!end && rendered.optBoolean("historyPartial") && pages <= mark.pages) return Jump.OLDER;
                if (rows.isEmpty()) return null;
                position = Math.min(mark.position, rows.size() - 1);
            }
            Jump result = new Jump(position, mark.offset);
            cancel();
            return result;
        }
    }

    private final Map<Chat, Mark> marks = new LinkedHashMap<>(32, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Chat, Mark> entry) {
            return size() > 32;
        }
    };

    void save(String computer, String id, List<ChatRows.Row> rows, int position, int offset, int pages) {
        if (computer.isEmpty() || id.isEmpty()) return;
        Chat chat = new Chat(computer, id);
        if (position < 0) marks.remove(chat);
        else if (position < rows.size()) marks.put(chat, new Mark(rows.get(position).key, position, offset, pages));
    }

    Mark get(String computer, String id) { return marks.get(new Chat(computer, id)); }
    Restore resume(String computer, String id) {
        Chat chat = new Chat(computer, id);
        return new Restore(chat, marks.get(chat));
    }
    void forget(String computer, String id) { marks.remove(new Chat(computer, id)); }
    void clear() { marks.clear(); }
}
