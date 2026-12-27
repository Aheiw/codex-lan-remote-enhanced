package dev.codexlan.remote;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/** Activity-local selection. Names and positions are never creation targets. */
final class WorkspaceCatalog {
    private final Map<String,String> names = new LinkedHashMap<>();
    private JSONArray source;
    private String computer = "", selected = "";
    private boolean canCreate;

    boolean update(JSONObject state) {
        String owner = state.optString("computer");
        JSONArray next = state.optJSONArray("workspaces");
        boolean allowed = state.optBoolean("online") && !owner.isEmpty()
            && (!state.has("canCreateThreads") || state.optBoolean("canCreateThreads"));
        if (computer.equals(owner) && source == next && canCreate == allowed) return false;
        if (!computer.equals(owner)) selected = "";
        computer = owner;
        canCreate = allowed;
        if (source != next) {
            source = next;
            names.clear();
            for (int i = 0; next != null && i < next.length(); i++) {
                JSONObject row = next.optJSONObject(i);
                if (row == null || !(row.opt("id") instanceof String) || !(row.opt("name") instanceof String)) continue;
                String id = row.optString("id"), name = row.optString("name").trim();
                if (!id.trim().isEmpty() && !name.isEmpty()) names.putIfAbsent(id, name);
            }
        }
        if (!names.containsKey(selected)) selected = "";
        return true;
    }

    String selected() { return selected; }
    boolean isEmpty() { return names.isEmpty(); }
    boolean canCreate() { return canCreate; }
    String label(String id) { return id.isEmpty() ? "全部工作区" : names.get(id); }

    static boolean permits(JSONObject state, String base) {
        WorkspaceCatalog latest = new WorkspaceCatalog();
        latest.update(state);
        if (!latest.canCreate || base.isEmpty()) return false;
        if (base.startsWith("project:")) return latest.names.containsKey(base.substring(8));
        return latest.source == null && MobileState.catalogContains(state.optJSONArray("catalog"), base);
    }

    boolean select(String id) {
        if (!id.isEmpty() && !names.containsKey(id)) return false;
        selected = id;
        return true;
    }

    List<String> choices(String query, boolean creating) {
        String filter = query.trim().toLowerCase(Locale.ROOT);
        List<String> result = new ArrayList<>();
        if (!creating && filter.isEmpty()) result.add("");
        for (Map.Entry<String,String> entry : names.entrySet()) {
            if (entry.getValue().toLowerCase(Locale.ROOT).contains(filter)) result.add(entry.getKey());
        }
        return result;
    }

    String creationTarget(JSONObject row) {
        String group = row.optString("groupId");
        if (!canCreate || !group.startsWith("project:")) return "";
        String id = row.optString("workspaceId");
        // Older catalogs only supplied the thread ID. Never fall back after a removal.
        if (source == null && id.isEmpty()) return row.optString("id");
        return names.containsKey(id) && group.equals("project:" + id) ? group : "";
    }
}
