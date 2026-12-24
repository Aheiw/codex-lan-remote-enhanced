package dev.codexlan.remote;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** One round visits each catalog entry once, even while the user scrolls or filters. */
final class SidebarStatus {
    private static final int BATCH = 12;
    private static final long FALSE_GRACE_MS = 4000;
    private final Set<String> remaining = new LinkedHashSet<>();
    private final Map<String, Long> falseSince = new HashMap<>();
    private Set<String> lastCatalog = new LinkedHashSet<>();
    private boolean roundComplete;
    final Map<String, Boolean> working = new HashMap<>();
    private final Set<String> live = new LinkedHashSet<>();
    private String computer = "";

    void bind(String fingerprint) {
        if (computer.equals(fingerprint)) return;
        clear();
        computer = fingerprint;
    }

    void beginRound() {
        remaining.clear();
        roundComplete = false;
    }

    List<String> next(List<String> catalog, List<String> visible) {
        Set<String> available = new LinkedHashSet<>(catalog);
        if (!available.equals(lastCatalog)) {
            lastCatalog = available;
            remaining.clear();
            roundComplete = false;
        }
        if (roundComplete) return new ArrayList<>();
        if (remaining.isEmpty()) {
            remaining.addAll(visible);
            remaining.addAll(working.keySet());
            remaining.retainAll(available);
            remaining.addAll(available);
        }
        remaining.retainAll(available);
        remaining.removeAll(live);
        List<String> batch = new ArrayList<>();
        for (String id : visible) {
            if (batch.size() == BATCH) break;
            if (remaining.remove(id)) batch.add(id);
        }
        java.util.Iterator<String> ids = remaining.iterator();
        while (ids.hasNext() && batch.size() < BATCH) {
            batch.add(ids.next());
            ids.remove();
        }
        if (remaining.isEmpty()) roundComplete = true;
        return batch;
    }

    boolean more() { return !remaining.isEmpty(); }
    boolean needsRefresh() { return !roundComplete; }

    long queueIdleCheck(long now) {
        if (!roundComplete || falseSince.isEmpty()) return -1;
        long delay = 0;
        for (Map.Entry<String,Long> entry : falseSince.entrySet()) {
            if (live.contains(entry.getKey()) || !lastCatalog.contains(entry.getKey())) continue;
            remaining.add(entry.getKey());
            delay = Math.max(delay, entry.getValue() + FALSE_GRACE_MS - now);
        }
        if (remaining.isEmpty()) return -1;
        roundComplete = false;
        return delay;
    }

    boolean merge(Map<String, Boolean> result, long now) {
        boolean changed = false;
        for (Map.Entry<String, Boolean> entry : result.entrySet()) {
            String id = entry.getKey();
            if (live.contains(id)) continue;
            if (entry.getValue()) {
                changed |= working.put(id, true) == null;
                falseSince.remove(id);
            } else if (working.containsKey(id)) {
                falseSince.putIfAbsent(id, now);
                if (now - falseSince.get(id) >= FALSE_GRACE_MS) {
                    working.remove(id);
                    falseSince.remove(id);
                    changed = true;
                }
            }
        }
        return changed;
    }

    // Metadata-only means the transcript was omitted, not the live task state.
    private void observe(JSONObject row) {
        String id = row.optString("id");
        if (id.isEmpty() || !row.optBoolean("ready")) return;
        if (ConversationStatus.working(row)) {
            working.put(id, true);
        } else {
            if (row.optBoolean("ownerPending") || (row.optBoolean("historyPending") && !row.optBoolean("metadataOnly"))) return;
            if (row.optBoolean("metadataOnly") && (!row.has("activeTurnId")
                    || !"idle".equals(row.optString("runtimeStatus")))) return;
            if (!row.has("activeTurnId") && !"idle".equals(row.optString("runtimeStatus"))) return;
            working.remove(id);
        }
        live.add(id);
        falseSince.remove(id);
    }

    void observeThreads(JSONArray threads) {
        if (threads == null) return;
        live.clear();
        for (int i = 0; i < threads.length(); i++) {
            JSONObject row = threads.optJSONObject(i);
            if (row != null) observe(row);
        }
    }

    void applySnapshot(List<JSONObject> rows) {
        Set<String> available = new LinkedHashSet<>();
        live.clear();
        for (JSONObject row : rows) {
            String id = row.optString("id");
            if (id.isEmpty()) continue;
            available.add(id);
            observe(row);
        }
        if (available.isEmpty()) return;
        falseSince.keySet().retainAll(available);
        working.keySet().retainAll(available);
    }

    void clear() {
        remaining.clear();
        live.clear();
        falseSince.clear();
        working.clear();
        lastCatalog = new LinkedHashSet<>();
        roundComplete = false;
    }
}
