package dev.codexlan.remote;

import org.json.JSONObject;

final class ConversationStatus {
    private ConversationStatus() {}

    static boolean working(JSONObject row) {
        if (row == null || !row.optBoolean("ready", true)) return false;
        if (row.optBoolean("ownerWorking") || row.optJSONObject("requestStatus") != null) return true;
        if (row.has("activeTurnId")) {
            String activeTurnId = row.optString("activeTurnId").trim();
            return !activeTurnId.isEmpty() && !"null".equals(activeTurnId);
        }
        return "active".equals(row.optString("runtimeStatus"));
    }

    static boolean working(JSONObject row, String selected, java.util.Map<String,Boolean> confirmed) {
        String id = row.optString("id");
        Boolean active = confirmed.get(id);
        if (id.equals(selected) && row.optBoolean("ready")) {
            if (row.optBoolean("historyPending") || row.optBoolean("metadataOnly") || row.optBoolean("ownerPending")
                    || !row.has("activeTurnId") && !row.has("runtimeStatus")) {
                return working(row) || Boolean.TRUE.equals(active);
            }
            return working(row);
        }
        return Boolean.TRUE.equals(active);
    }
}
