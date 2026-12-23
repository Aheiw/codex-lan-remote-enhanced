package dev.codexlan.remote;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONObject;

/** One round visits each catalog entry once, even while the user scrolls or filters. */
final class SidebarStatus {
    private static final int BATCH = 12;
    private static final long STALE_MS = 15000;
    private static final long FALSE_GRACE_MS = 4000;
    private final Set<String> remaining = new LinkedHashSet<>();
    private final Map<String, Long> lastActive = new HashMap<>();
    private final Map<String, Long> falseSince = new HashMap<>();
    private Set<String> lastCatalog = new LinkedHashSet<>();
    private boolean roundComplete;
    final Map<String, Boolean> working = new HashMap<>();

    List<String> next(List<String> catalog, List<String> visible) {
        Set<String> available = new LinkedHashSet<>(catalog);
        if (!available.equals(lastCatalog)) {
            lastCatalog = available;
            remaining.clear();
            roundComplete = false;
        }
        remaining.retainAll(available);
        if (roundComplete) return new ArrayList<>();
        if (remaining.isEmpty()) {
            remaining.addAll(visible);
            remaining.addAll(working.keySet());
            remaining.retainAll(available);
            remaining.addAll(available);
        }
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

    boolean merge(Map<String, Boolean> result, long now) {
        for (Map.Entry<String, Boolean> entry : result.entrySet()) {
            String id = entry.getKey();
            if (entry.getValue()) {
                lastActive.put(id, now);
                falseSince.remove(id);
            } else if (lastActive.containsKey(id)) {
                falseSince.putIfAbsent(id, now);
                Long started = falseSince.get(id);
                if (started != null && now - started >= FALSE_GRACE_MS
                        && now - lastActive.get(id) >= STALE_MS) {
                    lastActive.remove(id);
                    falseSince.remove(id);
                }
            }
        }
        java.util.Iterator<Map.Entry<String, Long>> idle = lastActive.entrySet().iterator();
        while (idle.hasNext()) {
            Map.Entry<String, Long> entry = idle.next();
            Long since = falseSince.get(entry.getKey());
            if (since != null && now - since >= FALSE_GRACE_MS
                    && now - entry.getValue() >= STALE_MS) {
                falseSince.remove(entry.getKey());
                idle.remove();
            }
        }
        if (working.keySet().equals(lastActive.keySet())) return false;
        working.clear();
        for (String id : lastActive.keySet()) working.put(id, true);
        return true;
    }

    /**
     * The main state stream is authoritative. A row without a usable live
     * status is retained until a later snapshot explicitly says it is idle.
     */
    boolean applySnapshot(List<JSONObject> rows, long now) {
        Set<String> available = new LinkedHashSet<>();
        for (JSONObject row : rows) {
            String id = row.optString("id");
            if (id.isEmpty()) continue;
            available.add(id);
            if (!row.optBoolean("ready", false) || row.optBoolean("historyPending") || row.optBoolean("metadataOnly")) continue;
            boolean hasExplicitStatus = row.has("activeTurnId") || row.has("runtimeStatus");
            if (!hasExplicitStatus) continue;
            if (ConversationStatus.working(row)) {
                lastActive.put(id, now);
                falseSince.remove(id);
            } else {
                lastActive.remove(id);
                falseSince.remove(id);
            }
        }
        lastActive.keySet().retainAll(available);
        falseSince.keySet().retainAll(available);
        boolean changed = !working.keySet().equals(lastActive.keySet());
        if (changed) {
            working.clear();
            for (String id : lastActive.keySet()) working.put(id, true);
        }
        return changed;
    }

    void clear() {
        remaining.clear();
        lastActive.clear();
        falseSince.clear();
        working.clear();
        lastCatalog = new LinkedHashSet<>();
        roundComplete = false;
    }
}
