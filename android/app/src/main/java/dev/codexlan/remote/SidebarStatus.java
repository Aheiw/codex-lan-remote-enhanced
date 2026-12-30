package dev.codexlan.remote;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** Catalog-wide status reads, independent of scrolling and filtering. */
final class SidebarStatus {
    private static final int BATCH = 12;
    private static final long FALSE_GRACE_MS = 4000;
    private static final long[] BUSY_DELAYS_MS = {800, 1600, 3200};
    private final Set<String> remaining = new LinkedHashSet<>();
    private boolean filterLive;
    private final Map<String, Long> falseSince = new HashMap<>();
    private final Set<String> idleChecks = new HashSet<>();
    private final Set<String> missing = new HashSet<>();
    // Flip the mark on reorder. An ID with the new mark was already seen in this scan.
    private Map<String, Boolean> catalog;
    private boolean catalogMark;
    private Set<String> hiddenIds = Collections.emptySet();
    private List<String> snapshotRowIds;
    private boolean mayHaveStaleIds;
    private boolean roundComplete;
    private long nextReadAt;
    private int busyRetries;
    private List<String> pendingBatch;
    private final Set<String> newerLive = new HashSet<>();
    final Map<String, Boolean> working = new HashMap<>();
    private final Map<String, Boolean> liveMarks = new LinkedHashMap<>();
    private final Set<String> live = liveMarks.keySet();
    private boolean liveMark;
    private List<String> snapshotLive = new ArrayList<>();
    private List<String> observedLive = new ArrayList<>();
    private String computer = "";

    void bind(String fingerprint) {
        if (computer.equals(fingerprint)) return;
        clear();
        computer = fingerprint;
    }

    boolean boundTo(String fingerprint) { return computer.equals(fingerprint); }

    void beginRound() {
        remaining.clear();
        pendingBatch = null;
        newerLive.clear();
        roundComplete = false;
        idleChecks.clear();
        missing.clear();
        nextReadAt = 0;
        busyRetries = 0;
    }

    private void enqueueNonLive(Collection<String> ids) {
        if (live.isEmpty()) {
            remaining.addAll(ids);
            return;
        }
        for (String id : ids) {
            if (!live.contains(id)) remaining.add(id);
        }
    }

    List<String> next(List<String> visible, PendingArchives archives) {
        if (catalog == null || catalog.isEmpty()) {
            roundComplete = true;
            return Collections.emptyList();
        }
        // Archive actions can change between the snapshot and a scheduled batch.
        Set<String> snapshotIds = catalog.keySet();
        Set<String> hidden = archives.hiddenIn(computer, snapshotIds, hiddenIds);
        if (!hidden.equals(hiddenIds)) {
            hiddenIds = hidden;
            beginRound();
        }
        if (roundComplete) return Collections.emptyList();
        boolean visibleQueued = false;
        if (remaining.isEmpty()) {
            // A small viewport without working rows can be picked directly from the catalog queue.
            visibleQueued = visible.size() > BATCH || !working.isEmpty();
            if (visibleQueued) {
                enqueueNonLive(visible);
                enqueueNonLive(working.keySet());
                remaining.retainAll(snapshotIds);
            }
            enqueueNonLive(snapshotRowIds != null ? snapshotRowIds : snapshotIds);
            if (!hiddenIds.isEmpty()) remaining.removeAll(hiddenIds);
        } else if (filterLive && !live.isEmpty()) {
            // Dispatch only removes IDs. Recheck the intersection when either set gains candidates.
            remaining.removeAll(live);
        }
        filterLive = false;
        List<String> batch = new ArrayList<>(BATCH);
        if (!visibleQueued) {
            for (int i = 0; i < visible.size() && batch.size() < BATCH; i++) {
                String id = visible.get(i);
                if (remaining.remove(id)) batch.add(id);
            }
        }
        if (batch.size() < BATCH && !remaining.isEmpty()) {
            Iterator<String> ids = remaining.iterator();
            while (ids.hasNext() && batch.size() < BATCH) {
                batch.add(ids.next());
                ids.remove();
            }
        }
        if (remaining.isEmpty()) roundComplete = true;
        newerLive.clear();
        pendingBatch = batch.isEmpty() ? null : batch;
        return batch;
    }

    // Each next() builds a new list. Equal IDs from a later round are a different request.
    boolean isPending(List<String> batch) { return batch != null && batch == pendingBatch; }

    boolean completeBatch(List<String> batch) {
        if (!isPending(batch)) return false;
        pendingBatch = null;
        busyRetries = 0;
        return true;
    }

    void cancelBatch(List<String> batch) {
        if (!isPending(batch)) return;
        pendingBatch = null;
        newerLive.clear();
        remaining.addAll(batch);
        filterLive = true;
        roundComplete = false;
    }

    void gatewayBusy(List<String> batch, long now) {
        if (!isPending(batch)) return;
        // Retiring the phone's read channel does not release the gateway slot immediately.
        cancelBatch(batch);
        if (busyRetries < BUSY_DELAYS_MS.length) {
            nextReadAt = now + BUSY_DELAYS_MS[busyRetries++];
            return;
        }
        // The limit applies to the whole session, not just these IDs.
        missing.addAll(remaining);
        missing.removeAll(live);
        remaining.clear();
        roundComplete = true;
    }

    boolean more() { return !remaining.isEmpty(); }
    boolean needsRefresh() { return !roundComplete; }
    boolean checking() { return !roundComplete || pendingBatch != null; }
    boolean roundIncomplete() { return !missing.isEmpty(); }

    void noteMissing(List<String> batch, Map<String, Boolean> result) {
        if (result.keySet().containsAll(batch)) return;
        for (String id : batch) {
            if (!result.containsKey(id) && !live.contains(id) && !newerLive.contains(id)) missing.add(id);
        }
    }

    long refreshDelay(long requested, long now) {
        return Math.max(requested, nextReadAt - now);
    }

    long delayAfterBatch(boolean emptyResult, long now) {
        if (!roundComplete) return emptyResult ? 1000 : 80;
        // The final batch can be empty even when earlier batches reported idle.
        return queueIdleCheck(now);
    }

    long queueIdleCheck(long now) {
        // A newly unsubscribed row can need its first check while others are being rechecked.
        if (!roundComplete || catalog == null || falseSince.isEmpty()) return -1;
        long delay = 0;
        for (Map.Entry<String,Long> entry : falseSince.entrySet()) {
            if (live.contains(entry.getKey()) || hiddenIds.contains(entry.getKey()) || !catalog.containsKey(entry.getKey())) continue;
            if (!idleChecks.add(entry.getKey())) continue;
            remaining.add(entry.getKey());
            delay = Math.max(delay, entry.getValue() + FALSE_GRACE_MS - now);
        }
        if (remaining.isEmpty()) return -1;
        roundComplete = false;
        nextReadAt = now + delay;
        return delay;
    }

    private void resetIdle(String id) {
        if (falseSince.remove(id) != null) idleChecks.remove(id);
    }

    boolean merge(Map<String, Boolean> result, long now) {
        boolean changed = false;
        for (Map.Entry<String, Boolean> entry : result.entrySet()) {
            String id = entry.getKey();
            if (live.contains(id) || newerLive.contains(id) || (catalog != null && !catalog.containsKey(id))) continue;
            if (!missing.isEmpty()) missing.remove(id);
            if (entry.getValue()) {
                changed |= working.put(id, true) == null;
                resetIdle(id);
            } else if (working.containsKey(id)) {
                falseSince.putIfAbsent(id, now);
                if (now - falseSince.get(id) >= FALSE_GRACE_MS) {
                    working.remove(id);
                    resetIdle(id);
                    changed = true;
                }
            }
        }
        newerLive.clear();
        return changed;
    }

    private static boolean confirmedIdle(JSONObject row) {
        if (row.optBoolean("ownerPending")) return false;
        if (row.optBoolean("metadataOnly")) {
            // Background rows omit history and need both signals to confirm idle.
            return row.has("activeTurnId") && "idle".equals(row.optString("runtimeStatus"));
        }
        return !row.optBoolean("historyPending")
            && (row.has("activeTurnId") || "idle".equals(row.optString("runtimeStatus")));
    }

    // Update work on every confirmed row, but count each live ID only once per scan.
    private boolean observe(JSONObject row, String id) {
        if (!row.optBoolean("ready")) return false;
        if (ConversationStatus.workingWhenReady(row)) {
            working.put(id, true);
        } else {
            if (!confirmedIdle(row)) return false;
            working.remove(id);
        }
        Boolean previous = liveMarks.put(id, liveMark);
        // Only non-live rows can acquire missing results or an idle confirmation deadline.
        if (previous != null) return previous != liveMark;
        // A broadcast can introduce IDs outside the drawer. The next snapshot prunes them.
        if (catalog != null && !catalog.containsKey(id)) mayHaveStaleIds = true;
        filterLive = true;
        if (!missing.isEmpty()) missing.remove(id);
        resetIdle(id);
        return true;
    }

    private void pruneLive(int observed) {
        int stale = live.size() - observed;
        if (stale == 0) return;
        if (observed == 0) {
            live.clear();
            return;
        }
        // Each confirmed ID was counted once. Stop after the last stale mark.
        Iterator<Boolean> marks = liveMarks.values().iterator();
        while (marks.hasNext()) {
            if (marks.next() == liveMark) continue;
            marks.remove();
            if (--stale == 0) break;
        }
    }

    private void protectPendingLive() {
        // Switching chats can drop a subscription before an older read returns.
        // Only the outstanding batch (at most 12 IDs) can have a conflicting reply.
        if (pendingBatch != null && !live.isEmpty()) {
            for (int i = 0; i < pendingBatch.size(); i++) {
                String id = pendingBatch.get(i);
                if (live.contains(id)) newerLive.add(id);
            }
        }
    }

    void observeThreads(JSONArray threads) {
        if (threads == null) return;
        protectPendingLive();
        liveMark = !liveMark;
        int observed = 0;
        try {
            for (int i = 0; i < threads.length(); i++) {
                JSONObject row = threads.optJSONObject(i);
                if (row == null) continue;
                String id = row.optString("id");
                if (!id.isEmpty() && observe(row, id)) observed++;
            }
        } finally {
            // Even an interrupted broadcast replaces the old subscriptions with its confirmed prefix.
            pruneLive(observed);
        }
    }

    boolean applySnapshot(List<JSONObject> rows, PendingArchives archives) {
        boolean changed = applySnapshot(rows);
        boolean wasComplete = roundComplete;
        // The Activity can update live before the drawer receives the same broadcast.
        // Compare drawer snapshots, not the order in which the two receivers ran.
        boolean coverageChanged = snapshotLive.size() != live.size();
        boolean recheck = !changed && (roundComplete || !remaining.isEmpty());
        for (int i = 0; i < snapshotLive.size(); i++) {
            String id = snapshotLive.get(i);
            if (live.contains(id)) continue;
            coverageChanged = true;
            if (!recheck) continue;
            if (archives.hides(computer, id)) {
                if (hiddenIds.isEmpty()) hiddenIds = new HashSet<>();
                hiddenIds.add(id);
            } else {
                remaining.add(id);
                roundComplete = false;
            }
        }
        if (coverageChanged) {
            // Rechecks follow catalog order, independent of subscription order.
            List<String> previous = snapshotLive;
            snapshotLive = observedLive;
            observedLive = previous;
            observedLive.clear();
        }
        if (changed) return true;
        // A fresh round will read all exclusions in next(). A finished one has no next() scheduled.
        if (!hiddenIds.isEmpty() && (roundComplete || !remaining.isEmpty())) {
            Iterator<String> hidden = hiddenIds.iterator();
            while (hidden.hasNext()) {
                String id = hidden.next();
                if (archives.hides(computer, id)) continue;
                hidden.remove();
                idleChecks.remove(id);
                remaining.add(id);
                // Keep restored IDs queued until dispatch, when subscriptions may have changed.
                if (!filterLive && !live.isEmpty()) {
                    // For a large set of possible restorations, scan the smaller live set once.
                    filterLive = hiddenIds.size() >= live.size() || live.contains(id);
                }
                roundComplete = false;
            }
        }
        return wasComplete && !roundComplete;
    }

    boolean applySnapshot(List<JSONObject> rows) {
        protectPendingLive();
        observedLive.clear();
        liveMark = !liveMark;
        boolean changed;
        try {
            changed = readSnapshot(rows);
        } catch (RuntimeException | Error failure) {
            // A broadcast may arrive before the next drawer rebuild. Keep all surviving marks in sync.
            liveMarks.replaceAll((id, mark) -> liveMark);
            throw failure;
        }
        pruneLive(observedLive.size());
        if (changed || mayHaveStaleIds) {
            falseSince.keySet().retainAll(catalog.keySet());
            working.keySet().retainAll(catalog.keySet());
            mayHaveStaleIds = false;
        }
        if (changed) {
            beginRound();
            roundComplete = catalog.isEmpty();
            hiddenIds = Collections.emptySet();
        }
        return changed;
    }

    private boolean readSnapshot(List<JSONObject> rows) {
        // A failed scan can leave partial order and marks. Publish only a complete order.
        List<String> order = snapshotRowIds;
        snapshotRowIds = null;
        if (order == null || order.size() != rows.size()) return resizeSnapshot(rows, order);
        // Row objects can be replaced without changing the ordered catalog.
        for (int i = 0; i < rows.size(); i++) {
            JSONObject row = rows.get(i);
            String id = row.optString("id");
            if (!id.equals(order.get(i))) return reorderSnapshot(rows, order, i);
            if (observe(row, id)) observedLive.add(id);
        }
        snapshotRowIds = order;
        return false;
    }

    private boolean resizeSnapshot(List<JSONObject> rows, List<String> order) {
        if (order == null) return rebuildSnapshot(rows, null, 0);
        int delta = rows.size() - order.size();
        // Rebuild on large changes to release oversized buffers or allocate once on growth.
        int start = Math.min(rows.size(), order.size());
        if (Math.abs(delta) >= start) return rebuildSnapshot(rows, null, 0);

        // Assume a tail edit until the first mismatch. The suffix must match at the old offset.
        String single = null;
        Set<String> additions = delta > 1 ? new LinkedHashSet<>(delta) : null;
        int matched = 0;
        for (; matched < rows.size(); matched++) {
            JSONObject row = rows.get(matched);
            String id = row.optString("id");
            if (matched < start && !id.equals(order.get(matched))) start = matched;
            if (matched >= start && matched < start + delta) {
                if (id.isEmpty() || catalog.containsKey(id)) break;
                if (delta == 1) single = id;
                else if (!additions.add(id)) break;
            } else if (matched >= start && !id.equals(order.get(matched - delta))) {
                break;
            }
            if (observe(row, id)) observedLive.add(id);
        }

        // Keep the observed prefix for a rebuild, but only commit membership on a full match.
        boolean complete = matched == rows.size();
        if (!complete && matched == start) return rebuildSnapshot(rows, order, matched);
        if (delta > 0) {
            if (delta == 1) order.add(start, single);
            else order.addAll(start, additions);
            if (complete) {
                for (int i = start; i < start + delta; i++) catalog.put(order.get(i), catalogMark);
            }
        } else {
            if (complete) {
                for (int i = start; i < start - delta; i++) catalog.remove(order.get(i));
            }
            if (delta == -1) order.remove(start);
            else order.subList(start, start - delta).clear();
        }
        if (!complete) return rebuildSnapshot(rows, order, matched);
        snapshotRowIds = order;
        return true;
    }

    private boolean reorderSnapshot(List<JSONObject> rows, List<String> order, int matched) {
        catalogMark = !catalogMark;
        Set<String> additions = null;
        // A duplicate can also refer back to the already observed prefix.
        for (int i = 0; i < matched; i++) catalog.replace(order.get(i), catalogMark);
        for (int i = matched; i < order.size(); i++) {
            JSONObject row = rows.get(i);
            String id = row.optString("id");
            Boolean previous = catalog.replace(id, catalogMark);
            if (previous == null) {
                // A run of entirely new IDs at the front is cheaper to rebuild in bulk.
                if (id.isEmpty() || (additions != null && additions.size() == i)) return rebuildSnapshot(rows, order, i);
                if (additions == null) additions = new HashSet<>();
                if (!additions.add(id)) return rebuildSnapshot(rows, order, i);
            } else if (previous == catalogMark) {
                return rebuildSnapshot(rows, order, i);
            }
            order.set(i, id);
            if (observe(row, id)) observedLive.add(id);
        }
        if (additions != null) {
            // Equal lengths and unique IDs mean each addition displaced one old ID.
            catalog.values().removeIf(marker -> marker != catalogMark);
            for (String id : additions) catalog.put(id, catalogMark);
        }
        snapshotRowIds = order;
        return additions != null;
    }

    private boolean rebuildSnapshot(List<JSONObject> rows, List<String> order, int matched) {
        Map<String, Boolean> available = new LinkedHashMap<>(rows.size());
        List<String> rowIds = new ArrayList<>(rows.size());
        // The accepted prefix was already observed, including any moves and live changes.
        for (int i = 0; i < matched; i++) {
            String id = order.get(i);
            rowIds.add(id);
            available.put(id, catalogMark);
        }
        live.clear();
        for (int i = 0; i < observedLive.size(); i++) liveMarks.put(observedLive.get(i), liveMark);
        for (int i = matched; i < rows.size(); i++) {
            JSONObject row = rows.get(i);
            String id = row.optString("id");
            rowIds.add(id);
            if (id.isEmpty()) continue;
            available.put(id, catalogMark);
            observe(row, id);
        }
        observedLive.clear();
        for (String id : live) observedLive.add(id);
        // A failed scan may have observed an ID outside this catalog.
        mayHaveStaleIds = true;
        // Keep the latest display order without restarting an in-progress round on reorder.
        boolean changed = catalog == null || !available.keySet().equals(catalog.keySet());
        catalog = available;
        // Updating live in place requires exactly one row per non-empty ID.
        snapshotRowIds = available.size() == rows.size() ? rowIds : null;
        return changed;
    }

    void clear() {
        beginRound();
        live.clear();
        snapshotLive.clear();
        observedLive.clear();
        falseSince.clear();
        working.clear();
        catalog = null;
        hiddenIds = Collections.emptySet();
        snapshotRowIds = null;
        mayHaveStaleIds = false;
    }
}
