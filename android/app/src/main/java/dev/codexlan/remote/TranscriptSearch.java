package dev.codexlan.remote;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.WeakHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/** One result per displayed message. Never index raw turn metadata or approval contents. */
final class TranscriptSearch {
    /** UI-thread state. While a scan runs, any number of updates need just one follow-up. */
    static final class Session {
        private TranscriptSearch current;
        private boolean dirty, locate;

        void change(String query) {
            String term = query.trim();
            current = term.isEmpty() ? null : new TranscriptSearch(term);
            dirty = locate = current != null;
        }

        boolean rowsChanged() {
            if (current == null || dirty) return false;
            dirty = true;
            return true;
        }

        TranscriptSearch begin() {
            dirty = false;
            return current;
        }

        boolean accepts(TranscriptSearch expected) { return current != null && current == expected; }
        boolean refreshPending() { return dirty; }
        boolean locating() { return locate; }
        void cancelJump() { locate = false; }
    }

    record Hit(String key, int position, String preview) {
        int locate(List<ChatRows.Row> rows) {
            if (position < rows.size() && key.equals(rows.get(position).key)) return position;
            for (int i = 0; i < rows.size(); i++) if (key.equals(rows.get(i).key)) return i;
            return -1;
        }
    }

    // Each query runs one scan at a time. A cancelled query cannot populate its successor.
    private static final Hit MISS = new Hit("", -1, "");
    private final String term;
    private Pattern pattern;
    private WeakHashMap<ChatRows.Row, Hit> matches;

    private TranscriptSearch(String term) {
        this.term = term;
    }

    List<Hit> find(List<ChatRows.Row> rows) {
        if (Thread.currentThread().isInterrupted()) return Collections.emptyList();
        if (pattern == null) {
            pattern = Pattern.compile(term, Pattern.LITERAL | Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
            matches = new WeakHashMap<>(rows.size());
        }
        // The matcher retains its last input, so only reuse the pattern between scans.
        Matcher match = pattern.matcher("");
        List<Hit> hits = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            if (Thread.currentThread().isInterrupted()) return Collections.emptyList();
            ChatRows.Row row = rows.get(i);
            boolean user = "user".equals(row.type);
            if (!user && !"message".equals(row.type)) continue;
            // Display rows have identity equality. Edits and file updates replace the row.
            Hit hit = matches.get(row);
            if (hit == null) {
                String preview = matchRow(match, row, user);
                if (Thread.currentThread().isInterrupted()) return Collections.emptyList();
                hit = preview == null ? MISS : new Hit(row.key, i, preview);
                matches.put(row, hit);
            } else if (hit != MISS && hit.position != i) {
                hit = new Hit(row.key, i, hit.preview);
                matches.put(row, hit);
            }
            if (hit != MISS) hits.add(hit);
        }
        return hits;
    }

    private static String matchRow(Matcher match, ChatRows.Row row, boolean user) {
        String text = row.data.optString("text");
        if (user && !text.isEmpty()) text = ChatRows.userText(text);
        String result = preview(match, text, user ? "提问 · " : "回复 · ");
        if (result == null) result = fileMatch(match, row.data.optJSONArray("files"));
        if (result == null) result = fileMatch(match, row.data.optJSONArray("linkFiles"));
        return result;
    }

    private static String fileMatch(Matcher match, JSONArray files) {
        for (int i = 0; files != null && i < files.length(); i++) {
            if (Thread.currentThread().isInterrupted()) return null;
            JSONObject file = files.optJSONObject(i);
            if (file == null) continue;
            String result = preview(match, file.optString("name"), "文件 · ");
            if (result != null) return result;
        }
        return null;
    }

    private static String preview(Matcher matcher, String text, String label) {
        if (!matcher.reset(text).find()) return null;
        int start = Math.max(0, matcher.start() - 10);
        int end = Math.min(text.length(), start + 92);
        if (start > 0 && Character.isLowSurrogate(text.charAt(start))) start--;
        if (end < text.length() && Character.isLowSurrogate(text.charAt(end))) end++;
        return label + (start == 0 ? "" : "…") + text.substring(start, end).replace('\n', ' ').replace('\r', ' ').trim()
            + (end == text.length() ? "" : "…");
    }

    static int select(List<Hit> hits, String retained, int firstVisible) {
        int nearest = -1;
        for (int i = 0; i < hits.size(); i++) {
            Hit hit = hits.get(i);
            if (hit.key.equals(retained)) return i;
            if (nearest < 0 && hit.position >= firstVisible) nearest = i;
        }
        return nearest < 0 ? hits.size() - 1 : nearest;
    }

    static int move(int index, int count, int step) {
        return count == 0 ? -1 : Math.floorMod(index + step, count);
    }
}
