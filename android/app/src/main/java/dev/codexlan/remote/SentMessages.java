package dev.codexlan.remote;

import org.json.*;
import java.util.*;

/** Local echoes for one paired computer. Reconciliation never submits a command. */
final class SentMessages {
    private static final class Pending {
        final String id, text;
        final Set<String> before;
        final JSONArray files;
        String delivery;
        Pending(String id, String text, Set<String> before, JSONArray files, String delivery) {
            this.id = id;
            this.text = text;
            this.before = new HashSet<>(before);
            this.files = files;
            this.delivery = delivery;
        }
    }
    private final Map<String, List<Pending>> pending = new HashMap<>();
    private final Map<String, Set<String>> matched = new HashMap<>();
    private final MobileState.PageProjection projection = new MobileState.PageProjection();

    static Map<String, JSONObject> users(JSONObject thread) throws Exception {
        Map<String, JSONObject> out = new LinkedHashMap<>();
        JSONArray turns = thread == null ? null : thread.optJSONArray("turns");
        if (turns == null) return out;
        for (int i = 0; i < turns.length(); i++) {
            JSONObject turn = turns.getJSONObject(i);
            JSONArray timeline = MobileState.timeline(turn);
            for (int j = 0; j < timeline.length(); j++) {
                JSONObject item = timeline.getJSONObject(j);
                if (!"user".equals(item.optString("type"))) continue;
                String clientId = item.optString("clientMessageId");
                String key = clientId.isEmpty() ? turn.optString("id") + ":" + item.optString("id", "item-" + j)
                    : "client:" + clientId;
                out.put(key, item);
            }
        }
        return out;
    }
    void accepted(String chat, String id, String text, Set<String> before) {
        accepted(chat, id, text, before, new JSONArray());
    }
    synchronized void accepted(String chat, String id, String text, Set<String> before, JSONArray files) {
        add(chat, id, text, before, files, "");
    }
    synchronized void pending(String chat, String id, String text, Set<String> before, JSONArray files) {
        add(chat, id, text, before, files, "发送中");
    }
    private void add(String chat, String id, String text, Set<String> before, JSONArray files, String delivery) {
        List<Pending> rows = pending.computeIfAbsent(chat, k -> new ArrayList<>());
        if (rows.stream().noneMatch(row -> row.id.equals(id))) rows.add(new Pending(id, text, before, files, delivery));
    }
    synchronized void confirmed(String chat, String id) {
        Pending row = find(chat, id);
        if (row != null) row.delivery = "";
    }
    synchronized void unconfirmed(String chat, String id) {
        Pending row = find(chat, id);
        if (row != null) row.delivery = "发送状态待确认";
    }
    synchronized void failed(String chat, String id) {
        List<Pending> rows = pending.get(chat);
        if (rows == null) return;
        rows.removeIf(row -> row.id.equals(id));
        if (rows.isEmpty()) clearChat(chat);
    }
    private void clearChat(String chat) {
        pending.remove(chat);
        matched.remove(chat);
    }
    private Pending find(String chat, String id) {
        List<Pending> rows = pending.get(chat);
        if (rows == null) return null;
        for (Pending row : rows) if (row.id.equals(id)) return row;
        return null;
    }
    JSONObject project(JSONObject thread, JSONObject older) throws Exception {
        // A matching text in a backfilled page is not an echo of a new send.
        JSONObject live = project(thread);
        return older == null ? live : MobileState.prependHistory(live, older, projection);
    }

    synchronized JSONObject project(JSONObject thread) throws Exception {
        String chat = thread.optString("id");
        List<Pending> rows = pending.get(chat);
        if (rows == null) return thread;
        Map<String, JSONObject> canonical = users(thread);
        Set<String> consumed = matched.computeIfAbsent(chat, k -> new HashSet<>());
        JSONArray visible = new JSONArray();
        Iterator<Pending> iterator = rows.iterator();
        while (iterator.hasNext()) {
            Pending row = iterator.next();
            String found = null;
            for (Map.Entry<String, JSONObject> entry : canonical.entrySet()) {
                String key = entry.getKey();
                if (row.before.contains(key) || consumed.contains(key)) continue;
                if (ChatRows.matchesUserText(row.text, entry.getValue().optString("text"))) {
                    found = key;
                    break;
                }
            }
            if (found != null) {
                consumed.add(found);
                iterator.remove();
                continue;
            }
            JSONObject item = new JSONObject().put("id", row.id).put("text", row.text).put("files", row.files);
            if (!row.delivery.isEmpty()) item.put("delivery", row.delivery);
            visible.put(item);
        }
        if (rows.isEmpty()) clearChat(chat);
        else consumed.retainAll(canonical.keySet());
        return MobileState.copyFields(thread).put("confirmedMessages", visible);
    }
}
