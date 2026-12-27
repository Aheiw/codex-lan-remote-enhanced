package dev.codexlan.remote;

import java.util.ArrayList;
import java.util.Collections;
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
    private Set<String> snapshotIds;
    private Set<String> hiddenIds = Collections.emptySet();
    private List<JSONObject> snapshotRows;
    private List<String> snapshotRowIds;
    private boolean mayHaveStaleIds;
    private boolean roundComplete;
    private boolean idleRound;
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
        idleRound = false;
    }

    List<String> next(List<String> visible, PendingArchives archives) {
        if (snapshotIds == null || snapshotIds.isEmpty()) {
            roundComplete = true;
            return Collections.emptyList();
        }
        // Archive actions can change between the snapshot and a scheduled batch.
        Set<String> hidden = archives.hiddenIn(computer, snapshotIds);
        if (!hidden.equals(hiddenIds)) {
            hiddenIds = hidden;
            beginRound();
        }
        if (roundComplete) return Collections.emptyList();
        if (remaining.isEmpty()) {
            remaining.addAll(visible);
            remaining.addAll(working.keySet());
            remaining.retainAll(snapshotIds);
            remaining.addAll(snapshotIds);
            remaining.removeAll(hiddenIds);
        }
        remaining.removeAll(live);
        List<String> batch = new ArrayList<>(BATCH);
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
        // One follow-up per round, even if a multi-batch response omits some IDs.
        if (idleRound || !roundComplete || snapshotIds == null || falseSince.isEmpty()) return -1;
        long delay = 0;
        for (Map.Entry<String,Long> entry : falseSince.entrySet()) {
            if (live.contains(entry.getKey()) || hiddenIds.contains(entry.getKey()) || !snapshotIds.contains(entry.getKey())) continue;
            remaining.add(entry.getKey());
            delay = Math.max(delay, entry.getValue() + FALSE_GRACE_MS - now);
        }
        if (remaining.isEmpty()) return -1;
        roundComplete = false;
        idleRound = true;
        return delay;
    }

    boolean merge(Map<String, Boolean> result, long now) {
        boolean changed = false;
        for (Map.Entry<String, Boolean> entry : result.entrySet()) {
            String id = entry.getKey();
            if (live.contains(id) || (snapshotIds != null && !snapshotIds.contains(id))) continue;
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
        if (snapshotIds != null && !snapshotIds.contains(id)) mayHaveStaleIds = true;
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

    private boolean sameSnapshotRows(List<JSONObject> rows) {
        if (snapshotRows == null || snapshotRowIds == null || snapshotRows.size() != rows.size()) return false;
        for (int i = 0; i < rows.size(); i++) {
            JSONObject row = rows.get(i);
            if (row != snapshotRows.get(i) || !row.optString("id").equals(snapshotRowIds.get(i))) return false;
        }
        return true;
    }

    private void pruneOutOfCatalog() {
        java.util.Iterator<String> falseIds = falseSince.keySet().iterator();
        while (falseIds.hasNext()) if (!snapshotIds.contains(falseIds.next())) falseIds.remove();
        java.util.Iterator<String> workingIds = working.keySet().iterator();
        while (workingIds.hasNext()) if (!snapshotIds.contains(workingIds.next())) workingIds.remove();
    }

    boolean applySnapshot(List<JSONObject> rows) {
        boolean stableRows = sameSnapshotRows(rows);
        live.clear();
        for (JSONObject row : rows) {
            String id = row.optString("id");
            if (id.isEmpty()) continue;
            observe(row);
        }
        if (stableRows) {
            // The row identities and IDs are unchanged, but live state may have
            // changed and a broadcast may have introduced a stale out-of-catalog ID.
            if (mayHaveStaleIds) {
                pruneOutOfCatalog();
                mayHaveStaleIds = false;
            }
            return false;
        }
        Set<String> available = new LinkedHashSet<>();
        List<String> rowIds = new ArrayList<>(rows.size());
        for (JSONObject row : rows) {
            String id = row.optString("id");
            rowIds.add(id);
            if (id.isEmpty()) continue;
            available.add(id);
        }
        // A live broadcast may have introduced an out-of-catalog ID since the last snapshot.
        falseSince.keySet().retainAll(available);
        working.keySet().retainAll(available);
        mayHaveStaleIds = false;
        // Keep the latest display order without restarting an in-progress round on reorder.
        boolean changed = !available.equals(snapshotIds);
        snapshotIds = available;
        snapshotRows = new ArrayList<>(rows);
        snapshotRowIds = rowIds;
        if (!changed) return false;
        beginRound();
        roundComplete = available.isEmpty();
        hiddenIds = Collections.emptySet();
        return true;
    }

    void clear() {
        beginRound();
        live.clear();
        falseSince.clear();
        working.clear();
        snapshotIds = null;
        hiddenIds = Collections.emptySet();
        snapshotRows = null;
        snapshotRowIds = null;
        mayHaveStaleIds = false;
    }
}
