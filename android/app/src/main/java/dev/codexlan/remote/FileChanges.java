package dev.codexlan.remote;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** Only the projected file list is evidence. A command, approval or tool input is not a file change. */
final class FileChanges {
    record Edit(String toolKey, int index, String name, String path, String lines, String diff, boolean partial) {
        String summary() {
            String amount = lines.isEmpty() ? "行数未知" : lines;
            if (index < 0) return partial ? "工具记录已截断" : "未提供可查看的差异";
            if (diff.isEmpty()) return amount + (partial ? " · 记录已截断，未返回差异" : " · 未返回差异");
            return amount + (partial ? " · 记录已截断" : " · 查看差异");
        }
    }
    record Turn(String id, String title, List<Edit> edits) {}

    // Catalog arrays are replaced, not mutated, when SessionService publishes new membership.
    static final class Access {
        private JSONArray catalog;
        private String owner, chat;
        private boolean member;

        boolean allows(JSONObject state, String computer, String id, boolean hidden) {
            if (hidden || state == null || computer.isEmpty() || id.isEmpty()
                    || !computer.equals(state.opt("computer"))) return false;
            JSONArray next = state.optJSONArray("catalog");
            if (next == null || next.length() == 0) {
                catalog = null;
                return ChatCatalog.contains(state, computer, id);
            }
            if (catalog != next || !computer.equals(owner) || !id.equals(chat)) {
                catalog = next;
                owner = computer;
                chat = id;
                member = ChatCatalog.contains(state, computer, id);
            }
            return member;
        }
    }

    static boolean completed(ChatRows.Row row) {
        return "tool".equals(row.type) && "fileChange".equals(row.data.opt("toolType"))
            && "completed".equals(row.data.opt("status"))
            && row.data.opt("turnId") instanceof String id && !id.isEmpty();
    }

    static final class Source {
        private List<ChatRows.Row> records = Collections.emptyList();
        private ChatRows.Row prompt;

        void accept(ChatRows.Row row) {
            if ("user".equals(row.type) && row.data.opt("turnId") instanceof String id
                    && (prompt == null || !id.equals(prompt.data.opt("turnId")))) prompt = row;
            if (!completed(row)) return;
            if (records.isEmpty()) records = new ArrayList<>();
            if (prompt != null && row.data.opt("turnId").equals(prompt.data.opt("turnId"))) {
                records.add(prompt);
                prompt = null;
            }
            records.add(row);
        }

        List<ChatRows.Row> records() { return records; }
    }

    static boolean same(List<ChatRows.Row> old, List<ChatRows.Row> next) {
        if (old.size() != next.size()) return false;
        for (int i = 0; i < old.size(); i++) {
            ChatRows.Row a = old.get(i), b = next.get(i);
            if (a != b && (!a.key.equals(b.key) || !a.signature.equals(b.signature))) return false;
        }
        return true;
    }

    private static String text(JSONObject file, String field) {
        return file.opt(field) instanceof String value ? value : "";
    }

    private static int count(JSONObject file, String field) {
        if (!(file.opt(field) instanceof Number number)) return -1;
        int n = number.intValue();
        return n >= 0 && n == number.doubleValue() ? n : -1;
    }

    static List<Turn> collect(List<ChatRows.Row> rows) {
        List<Turn> turns = new ArrayList<>();
        JSONObject prompt = null;
        Turn current = null;
        for (ChatRows.Row row : rows) {
            if ("user".equals(row.type) && row.data.opt("turnId") instanceof String id
                    && (prompt == null || !id.equals(prompt.opt("turnId")))) prompt = row.data;
            if (!completed(row)) continue;
            JSONObject tool = row.data;
            String id = tool.optString("turnId");
            if (current == null || !id.equals(current.id)) {
                String title = prompt != null && id.equals(prompt.opt("turnId")) ? ChatRows.navigationText(prompt) : "";
                current = new Turn(id, title.isEmpty() ? "轮次 " + id : title, new ArrayList<>());
                turns.add(current);
            }
            List<Edit> edits = current.edits;
            int start = edits.size();
            JSONArray files = tool.optJSONArray("files");
            for (int i = 0; files != null && i < files.length(); i++) {
                JSONObject file = files.optJSONObject(i);
                if (file == null) continue;
                String name = text(file, "name"), path = text(file, "path"), diff = text(file, "diff");
                if (name.isEmpty() && path.isEmpty()) continue;
                int added = count(file, "added"), removed = count(file, "removed");
                // Older gateways also report 0/0 when the diff is missing.
                String lines = added < 0 || removed < 0 || (added == 0 && removed == 0 && diff.isEmpty())
                    ? "" : "+" + added + "  -" + removed;
                edits.add(new Edit(row.key, i, name.isEmpty() ? path : name, path, lines, diff, tool.optBoolean("truncated")));
            }
            int shown = edits.size() - start;
            int missing = count(tool, "changeCount") - shown;
            if (missing > 0 || shown == 0) {
                String name = missing > 0 ? missing + " 项未返回文件详情" : "未返回文件详情";
                edits.add(new Edit(row.key, -1, name, "", "", "", tool.optBoolean("truncated")));
            }
        }
        // Keep the operation order within each turn, including repeated edits to one file.
        Collections.reverse(turns);
        return turns;
    }
}
