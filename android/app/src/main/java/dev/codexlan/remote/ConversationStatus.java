package dev.codexlan.remote;

import org.json.JSONObject;

final class ConversationStatus {
    private ConversationStatus() {}

    static boolean working(JSONObject row) {
        if (row == null || !row.optBoolean("ready", true)) return false;
        if (row.has("activeTurnId")) {
            String activeTurnId = row.optString("activeTurnId").trim();
            return !activeTurnId.isEmpty() && !"null".equals(activeTurnId);
        }
        return "active".equals(row.optString("runtimeStatus"));
    }

    static boolean working(JSONObject row, String selected, java.util.Map<String,Boolean> confirmed) {
        String id = row.optString("id");
        Boolean active = confirmed.get(id);
        if (id.equals(selected) && row.optBoolean("ready")) return working(row);
        return Boolean.TRUE.equals(active);
    }
}
