package dev.codexlan.remote;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/** The sidebar hides pending rows without changing the authoritative catalog or selection. */
final class PendingArchives {
    private final Set<String> ids = new HashSet<>();
    private String computer = "";

    boolean begin(String owner, String id) {
        if (id == null || id.isEmpty() || (!ids.isEmpty() && !computer.equals(owner))) return false;
        computer = owner;
        return ids.add(id);
    }

    void finish(String id) { ids.remove(id); }
    void clear() { ids.clear(); }
    boolean hides(String owner, String id) { return computer.equals(owner) && ids.contains(id); }

    Set<String> hiddenIn(String owner, Set<String> catalog, Set<String> previous) {
        if (ids.isEmpty() || !computer.equals(owner)) return Collections.emptySet();
        if (sameHiddenIds(catalog, previous)) return previous;
        Set<String> hidden = new HashSet<>(ids);
        hidden.retainAll(catalog);
        return hidden;
    }

    // Archive actions outside this catalog don't affect the current polling round.
    private boolean sameHiddenIds(Set<String> catalog, Set<String> previous) {
        int matched = 0;
        for (String id : ids) {
            if (!catalog.contains(id)) continue;
            if (!previous.contains(id)) return false;
            matched++;
        }
        return matched == previous.size();
    }

    String label(String owner) {
        if (!computer.equals(owner) || ids.isEmpty()) return "";
        return ids.size() == 1 ? "归档中…" : "正在归档 " + ids.size() + " 个会话…";
    }
}
