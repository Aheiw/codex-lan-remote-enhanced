package dev.codexlan.remote;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.json.JSONObject;

/** Group adjacent work between visible messages, keeping individual rows virtualized. */
final class ProcessRows {
    // Manual choices for an in-progress block expire once the next body arrives.
    private static String suffix(boolean current) {
        return current ? ":current" : ":past";
    }

    // Keep the reuse criteria on the derived rows, without retaining the block's steps.
    static final class Header extends ChatRows.Row {
        final int count, tools, failed;
        final boolean current, thinking;

        Header(String key, int count, boolean current, int tools, int failed, boolean thinking) throws Exception {
            super(key + suffix(current), "process", new JSONObject().put("count", count).put("current", current)
                .put("tools", tools).put("failed", failed).put("thinking", thinking));
            this.count = count;
            this.current = current;
            this.tools = tools;
            this.failed = failed;
            this.thinking = thinking;
        }
    }

    static final class Summary extends ChatRows.Row {
        final boolean open, current;

        Summary(ChatRows.Row source, boolean open, boolean current) throws Exception {
            super(source.key, source.type, MobileState.copyFields(source.data)
                .put("defaultOpen", open).put("choiceKey", source.key + suffix(current)));
            this.open = open;
            this.current = current;
        }
    }

    private static boolean plainBody(ChatRows.Row row) {
        return "user".equals(row.type) || "message".equals(row.type);
    }

    private static int findLastBody(List<ChatRows.Row> rows, int from) {
        for (int i = rows.size() - 1; i >= from; i--) {
            ChatRows.Row row = rows.get(i);
            if ("message".equals(row.type) || "user".equals(row.type) && !row.data.has("queuedId")) return i;
        }
        return -1;
    }

    static List<ChatRows.Row> prepare(List<ChatRows.Row> rows) throws Exception {
        int size = rows.size(), start = 0;
        while (start < size && plainBody(rows.get(start))) start++;
        if (start == size) return new ArrayList<>(rows);
        List<ChatRows.Row> result = null;
        int lastBody = -1;
        do {
            int end = start, tools = 0, failed = 0, lastSummary = -1;
            while (end < size) {
                ChatRows.Row row = rows.get(end);
                if ("summaries".equals(row.type)) lastSummary = end;
                else if ("tool".equals(row.type)) {
                    tools++;
                    if ("failed".equals(row.data.optString("status")) || row.data.optInt("exitCode") != 0) failed++;
                } else if (!"contextCompaction".equals(row.type)) break;
                end++;
            }
            if (result == null) {
                // After the first tool block, each extra header needs a separator and at least one step.
                int headers = tools == 0 ? 0 : 1 + (size - end) / 2;
                result = new ArrayList<>(size + Math.min(headers, Integer.MAX_VALUE - size));
                for (int i = 0; i < start; i++) result.add(rows.get(i));
                lastBody = findLastBody(rows, end);
            }
            boolean current = start > lastBody;
            if (tools > 0) {
                // A block can span turns; the first row alone does not identify its tail.
                ChatRows.Row first = rows.get(start);
                Header old = first.processHeader;
                if (old == null || old.count != end - start || old.current != current
                    || old.tools != tools || old.failed != failed || old.thinking != (lastSummary >= 0)) {
                    first.processHeader = new Header(first.key, end - start, current, tools, failed, lastSummary >= 0);
                }
                result.add(first.processHeader);
            }
            for (int i = start; i < end; i++) {
                ChatRows.Row row = rows.get(i);
                if ("summaries".equals(row.type)) {
                    boolean open = i == lastSummary && (current || tools > 0);
                    Summary old = row.preparedSummary;
                    if (old == null || old.open != open || old.current != current) {
                        row.preparedSummary = new Summary(row, open, current);
                    }
                    row = row.preparedSummary;
                }
                result.add(row);
            }
            start = end;
            if (start < size) {
                ChatRows.Row separator = rows.get(start++);
                if (!"question".equals(separator.type)) result.add(separator);
                while (start < size && plainBody(rows.get(start))) result.add(rows.get(start++));
            }
        } while (start < size);
        return result;
    }

    static boolean expanded(ChatRows.Row row, Map<String,Boolean> choices) {
        boolean current = row instanceof Header header ? header.current : row.data.optBoolean("current");
        return choices.getOrDefault(row.key, current);
    }

    static List<ChatRows.Row> visible(List<ChatRows.Row> rows, Map<String,Boolean> choices) {
        int capacity = rows.size();
        for (int i = 0; i < rows.size(); i++) {
            ChatRows.Row row = rows.get(i);
            if (!"process".equals(row.type)) continue;
            int count = row instanceof Header header ? header.count : row.data.optInt("count");
            if (!expanded(row, choices)) capacity -= count;
            else if (count >= 5) capacity++;
            i += count;
        }
        List<ChatRows.Row> result = new ArrayList<>(Math.max(0, capacity));
        for (int i = 0; i < rows.size(); i++) {
            ChatRows.Row row = rows.get(i);
            result.add(row);
            if (!"process".equals(row.type)) continue;
            int count = row instanceof Header header ? header.count : row.data.optInt("count");
            if (expanded(row, choices)) {
                if (count >= 5) {
                    result.addAll(rows.subList(i + 1, i + count + 1));
                    result.add(row.processEnd());
                } else {
                    // Avoid a temporary slice and copy for short groups on the UI thread.
                    for (int j = 1; j <= count; j++) result.add(rows.get(i + j));
                }
            }
            i += count;
        }
        return result;
    }
}
