package dev.codexlan.remote;

import org.json.JSONObject;

final class ConversationStatus {
    private ConversationStatus() {}

    static boolean working(JSONObject row) {
        if (row == null) return false;
        if (row.has("activeTurnId")) {
            String activeTurnId = row.optString("activeTurnId").trim();
            return !activeTurnId.isEmpty() && !"null".equals(activeTurnId);
        }
        return "active".equals(row.optString("runtimeStatus"));
    }
}
