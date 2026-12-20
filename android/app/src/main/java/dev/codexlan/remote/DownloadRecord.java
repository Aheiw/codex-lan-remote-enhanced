package dev.codexlan.remote;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class DownloadRecord {
    static JSONObject source(String fingerprint, String chat, JSONObject ref) throws JSONException {
        JSONObject row = new JSONObject().put("fingerprint", fingerprint).put("chat", chat)
            .put("id", ref.getString("id")).put("name", ref.optString("name", "file"))
            .put("kind", ref.optString("kind")).put("computer", ref.optBoolean("computer"));
        if (ref.has("selection")) {
            JSONArray selection = ref.getJSONArray("selection"), files = new JSONArray();
            for (int i = 0; i < selection.length(); i++) {
                JSONObject entry = selection.getJSONObject(i);
                files.put(new JSONObject().put("id", entry.getString("id"))
                    .put("name", entry.getString("name")).put("directory", entry.optBoolean("directory")));
            }
            row.put("selection", files);
        }
        return row;
    }

    static boolean matches(JSONObject row, String fingerprint) {
        return fingerprint != null && !fingerprint.isEmpty() && fingerprint.equals(row.optString("fingerprint"))
            && row.has("chat") && !row.optString("id").isEmpty();
    }
}
