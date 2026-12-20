package dev.codexlan.remote;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** One round visits each catalog entry once, even while the user scrolls or filters. */
final class SidebarStatus {
    private static final int BATCH = 12;
    private static final long STALE_MS = 15000;
    private final Set<String> remaining = new LinkedHashSet<>();
    private final Map<String, Long> lastActive = new HashMap<>();
    final Map<String, Boolean> working = new HashMap<>();

    List<String> next(List<String> catalog, List<String> visible) {
        Set<String> available = new LinkedHashSet<>(catalog);
        remaining.retainAll(available);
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
        return batch;
    }

    boolean more() { return !remaining.isEmpty(); }

    boolean merge(Map<String, Boolean> result, long now) {
        for (Map.Entry<String, Boolean> entry : result.entrySet()) {
            if (entry.getValue()) lastActive.put(entry.getKey(), now);
            else lastActive.remove(entry.getKey());
        }
        lastActive.values().removeIf(at -> now - at >= STALE_MS);
        if (working.keySet().equals(lastActive.keySet())) return false;
        working.clear();
        for (String id : lastActive.keySet()) working.put(id, true);
        return true;
    }

    void clear() {
        remaining.clear();
        lastActive.clear();
        working.clear();
    }
}
