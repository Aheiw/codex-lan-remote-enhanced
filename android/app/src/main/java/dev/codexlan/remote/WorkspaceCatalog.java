package dev.codexlan.remote;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/** Activity-local selection. Names and positions are never creation targets. */
final class WorkspaceCatalog {
    private static final Pattern ROOT_ID = Pattern.compile("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}");
    private static final Pattern UNSAFE_NAME = Pattern.compile(
        "^\\.|\\.$|[<>:\"/\\\\|?*\\x00-\\x1f\\x7f\\p{Cs}\\u202a-\\u202e\\u2066-\\u2069]"
        + "|^(?:con|prn|aux|nul|conin\\$|conout\\$|(?:com|lpt)[0-9\\u00b9\\u00b2\\u00b3]) *(?:\\.|$)",
        Pattern.CASE_INSENSITIVE);
    private final Map<String,String> names = new LinkedHashMap<>();
    private JSONArray source;
    private JSONObject root;
    private String computer = "", selected = "";
    private boolean canCreate;

    static boolean validName(String name) {
        return name != null && !name.isEmpty() && name.length() <= 80 && name.equals(name.trim())
            && !Character.isSpaceChar(name.charAt(0)) && !Character.isSpaceChar(name.charAt(name.length()-1))
            && !UNSAFE_NAME.matcher(name).find();
    }

    static boolean validRootId(String id) { return id != null && ROOT_ID.matcher(id).matches(); }

    static JSONObject readGrant(JSONObject response, String computer) throws Exception {
        if (!Boolean.TRUE.equals(response.opt("canCreateWorkspaces")) || computer.isEmpty()) return null;
        JSONArray roots = response.optJSONArray("workspaceRoots");
        JSONObject row = roots != null && roots.length() == 1 ? roots.optJSONObject(0) : null;
        if (row == null || !(row.opt("id") instanceof String id) || !validRootId(id)
                || !(row.opt("name") instanceof String name) || name.trim().isEmpty()
                || name.contains("/") || name.contains("\\") || name.contains(":")) return null;
        return new JSONObject().put("computer", computer).put("id", id).put("name", name);
    }

    private static JSONObject currentGrant(JSONObject state) {
        if (state == null || !state.optBoolean("online")) return null;
        JSONObject grant = state.optJSONObject("workspaceGrant");
        return grant != null && !state.optString("computer").isEmpty()
            && state.optString("computer").equals(grant.optString("computer")) ? grant : null;
    }

    static boolean permitsWorkspace(JSONObject state, String computer, String rootId) {
        JSONObject grant = currentGrant(state);
        return grant != null && computer.equals(grant.optString("computer")) && rootId.equals(grant.optString("id"));
    }

    String rootId() { return root == null ? "" : root.optString("id"); }
    String rootName() { return root == null ? "" : root.optString("name"); }

    static String creationResult(JSONObject receipt) {
        if (receipt == null || !Boolean.TRUE.equals(receipt.opt("directoryCreated")))
            return "创建结果未确认，请先在电脑检查，勿重复创建。";
        if (!Boolean.TRUE.equals(receipt.opt("projectRegistered")))
            return "目录已创建，项目登记未确认。请先在电脑检查，勿重复创建。";
        if (Boolean.TRUE.equals(receipt.opt("sidebarVisible"))) return "目录已创建，项目已登记到电脑侧栏。";
        if (Boolean.FALSE.equals(receipt.opt("sidebarVisible")))
            return "目录已创建，项目已登记，电脑侧栏暂未显示。请稍后刷新，勿重复创建。";
        return "目录已创建，项目已登记，电脑侧栏状态未确认。请稍后刷新，勿重复创建。";
    }

    boolean update(JSONObject state) {
        String owner = state.optString("computer");
        JSONArray next = state.optJSONArray("workspaces");
        JSONObject grant = currentGrant(state);
        boolean allowed = state.optBoolean("online") && !owner.isEmpty()
            && (!state.has("canCreateThreads") || state.optBoolean("canCreateThreads"));
        if (computer.equals(owner) && source == next && canCreate == allowed && root == grant) return false;
        if (!computer.equals(owner)) selected = "";
        computer = owner;
        root = grant;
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
