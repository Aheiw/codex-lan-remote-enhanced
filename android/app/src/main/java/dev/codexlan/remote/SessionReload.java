package dev.codexlan.remote;

import org.json.JSONArray;
import org.json.JSONObject;
import java.net.URLEncoder;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;

/** A manual read belongs to one computer, selection and catalog generation. */
final class SessionReload {
    final String target;
    String selected;
    final long revision;
    final Set<String> failed = new LinkedHashSet<>();
    final CountDownLatch frame = new CountDownLatch(1);
    volatile long epoch;
    volatile boolean awaitingFrame;
    boolean legacy;
    boolean reselect;

    SessionReload(String target, String selected, long epoch, long revision) {
        this.target = target;
        this.selected = selected;
        this.epoch = epoch;
        this.revision = revision;
    }

    boolean current(long version, long catalogRevision, String selection) {
        return epoch == version && revision == catalogRevision && selected.equals(selection);
    }

    String catalogPath() throws Exception {
        return target.isEmpty() ? "/v1/threads?reload=all"
            : "/v1/threads?reload=one&threadId=" + URLEncoder.encode(target, "UTF-8");
    }

    Map<String, Integer> previews(JSONObject response, JSONObject state) throws Exception {
        JSONObject report = response.optJSONObject("reload");
        legacy = report == null;
        if (!legacy) {
            JSONArray errors = report.getJSONArray("failed");
            for (int i = 0; i < errors.length(); i++) {
                String id = errors.getString(i);
                if (target.isEmpty() || target.equals(id)) failed.add(id);
            }
        }
        JSONArray rows = response.getJSONArray("threads");
        if (!target.isEmpty() && !MobileState.catalogContains(rows, target))
            throw new RemoteApi.ApiException(403, "会话已不在电脑列表中");

        // The catalog has already pruned removed rows. Only reload histories
        // the phone holds, plus an explicitly requested unopened conversation.
        Map<String, Integer> limits = new LinkedHashMap<>();
        JSONArray cached = state.optJSONArray("threads");
        if (target.isEmpty()) {
            for (int i = 0; cached != null && i < cached.length(); i++) {
                JSONObject chat = cached.getJSONObject(i);
                String id = chat.getString("id");
                JSONArray turns = chat.optJSONArray("turns");
                int count = turns == null ? 0 : turns.length();
                if (!id.isEmpty()) limits.put(id, Math.max(10, Math.min(50, count)));
            }
        } else limits.put(target, 50);
        limits.remove(selected);
        limits.keySet().removeAll(failed);
        if (!selected.isEmpty() && !failed.contains(selected) && (target.isEmpty() || selected.equals(target))) {
            JSONObject live = MobileState.rowById(cached, selected);
            // Old gateways ignore reload parameters. Reopening an idle chat
            // refreshes its watch, but must not reset an active request.
            reselect = legacy && live != null && MobileState.terminalStatusReady(live)
                && !ConversationStatus.working(live) && !hasRows(live, "approvals") && !hasRows(live, "questions");
            awaitingFrame = true;
        }
        return limits;
    }

    private static boolean hasRows(JSONObject row, String key) {
        JSONArray rows = row.optJSONArray(key);
        return rows != null && rows.length() > 0;
    }
}
