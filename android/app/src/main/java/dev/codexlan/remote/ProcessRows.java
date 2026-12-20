package dev.codexlan.remote;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.json.JSONObject;

/** Group adjacent work between visible messages, keeping individual rows virtualized. */
final class ProcessRows {
    private static boolean step(ChatRows.Row row) {
        return "summaries".equals(row.type) || "tool".equals(row.type) || "contextCompaction".equals(row.type);
    }

    static List<ChatRows.Row> prepare(List<ChatRows.Row> rows) throws Exception {
        List<ChatRows.Row> result = new ArrayList<>();
        int lastBody = -1;
        for (int i = 0; i < rows.size(); i++) {
            String type = rows.get(i).type;
            if ("message".equals(type) || "user".equals(type) && !rows.get(i).data.has("queuedId")) lastBody = i;
        }
        for (int start = 0; start < rows.size();) {
            ChatRows.Row first = rows.get(start);
            if (!step(first)) {
                if (!"question".equals(first.type)) result.add(first);
                start++;
                continue;
            }
            int end = start, tools = 0, failed = 0, lastSummary = -1;
            while (end < rows.size() && step(rows.get(end))) {
                ChatRows.Row row = rows.get(end);
                if ("summaries".equals(row.type)) lastSummary = end;
                else if ("tool".equals(row.type)) {
                    tools++;
                    if ("failed".equals(row.data.optString("status")) || row.data.optInt("exitCode") != 0) failed++;
                }
                end++;
            }
            boolean current = start > lastBody;
            // Manual choices for an in-progress block expire once the next body arrives.
            String key = first.key + (current ? ":current" : ":past");
            if (tools > 0) {
                JSONObject data = new JSONObject().put("count", end - start).put("current", current)
                    .put("tools", tools).put("failed", failed).put("thinking", lastSummary >= 0);
                result.add(new ChatRows.Row(key, "process", data));
            }
            for (int i = start; i < end; i++) {
                ChatRows.Row row = rows.get(i);
                if ("summaries".equals(row.type)) {
                    JSONObject data = MobileState.copyFields(row.data).put("defaultOpen", i == lastSummary && (current || tools > 0))
                        .put("choiceKey", row.key + (current ? ":current" : ":past"));
                    row = new ChatRows.Row(row.key, row.type, data);
                }
                result.add(row);
            }
            start = end;
        }
        return result;
    }

    static boolean expanded(ChatRows.Row row, Map<String,Boolean> choices) {
        return choices.getOrDefault(row.key, row.data.optBoolean("current"));
    }

    static List<ChatRows.Row> visible(List<ChatRows.Row> rows, Map<String,Boolean> choices) {
        List<ChatRows.Row> result = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            ChatRows.Row row = rows.get(i);
            result.add(row);
            if (!"process".equals(row.type)) continue;
            int count = row.data.optInt("count");
            if (expanded(row, choices)) {
                result.addAll(rows.subList(i + 1, i + count + 1));
                if (count >= 5) result.add(new ChatRows.Row(row.key + ":end", "processEnd", row.data));
            }
            i += count;
        }
        return result;
    }
}
