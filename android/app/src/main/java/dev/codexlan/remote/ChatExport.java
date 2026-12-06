package dev.codexlan.remote;

import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/** Formats a desktop or cached thread into readable Markdown for local export. */
final class ChatExport {
    static String filename(JSONObject thread) {
        String raw = thread == null ? "" : thread.optString("name");
        String cleaned = raw.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]+", " ").replaceAll("\\s+", " ").trim();
        if (cleaned.length() > 60) cleaned = cleaned.substring(0, 60).trim();
        if (cleaned.isEmpty()) cleaned = "codex-chat";
        return cleaned + ".md";
    }

    static String markdown(JSONObject thread) throws Exception {
        String title = thread == null ? "" : thread.optString("name").trim();
        if (title.isEmpty()) title = "Codex 会话";
        StringBuilder out = new StringBuilder();
        out.append("# ").append(title).append("\n");

        JSONArray turns = thread == null ? null : thread.optJSONArray("turns");
        if (turns == null || turns.length() == 0) {
            out.append("\n暂无对话内容。\n");
            return out.toString();
        }

        for (int i = 0; i < turns.length(); i++) {
            JSONObject turn = turns.optJSONObject(i);
            if (turn == null) continue;
            JSONArray timeline = MobileState.timeline(turn);
            for (int j = 0; j < timeline.length(); j++) {
                JSONObject item = timeline.optJSONObject(j);
                if (item == null) continue;
                String type = item.optString("type");
                if ("user".equals(type)) {
                    String text = item.optString("text").isEmpty() ? "" : ChatRows.userText(item.optString("text"));
                    appendTurnSection(out, "用户", text, item.optJSONArray("files"));
                } else if ("message".equals(type)) {
                    String text = ChatRows.displayText(item.optString("text"));
                    appendTurnSection(out, "助手", text, item.optJSONArray("files"));
                } else if ("tool".equals(type)) {
                    String toolLabel = toolSummary(item);
                    if (!toolLabel.isEmpty()) out.append("\n> ").append(toolLabel).append("\n");
                }
            }
            String turnStatus = turn.optString("status");
            String failure = turn.optString("failureReason");
            if ("failed".equals(turnStatus) || !failure.isEmpty() || "interrupted".equals(turnStatus) || "cancelled".equals(turnStatus)) {
                boolean isError = "failed".equals(turnStatus) || !failure.isEmpty();
                String label = isError ? MobileState.failureTitle(failure.isEmpty() ? "failed" : failure) : "任务已停止";
                out.append("\n> 状态: ").append(label).append("\n");
            }
        }

        JSONArray queued = thread.optJSONArray("queuedMessages");
        if (queued != null && queued.length() > 0) {
            out.append("\n## 待发送队列\n");
            for (int i = 0; i < queued.length(); i++) {
                JSONObject item = queued.optJSONObject(i);
                if (item == null) continue;
                String text = item.optString("text").trim();
                if (!text.isEmpty()) out.append("\n- ").append(text.replace('\n', ' ')).append("\n");
            }
        }
        return out.toString();
    }

    private static void appendTurnSection(StringBuilder out, String role, String text, JSONArray files) {
        String body = text == null ? "" : text.trim();
        boolean hasFiles = files != null && files.length() > 0;
        if (body.isEmpty() && !hasFiles) return;
        out.append("\n## ").append(role).append("\n");
        if (!body.isEmpty()) out.append("\n").append(body).append("\n");
        if (hasFiles) {
            out.append("\n");
            for (int i = 0; i < files.length(); i++) {
                JSONObject file = files.optJSONObject(i);
                if (file == null) continue;
                String name = file.optString("name", "附件");
                out.append("- 附件: ").append(name).append("\n");
            }
        }
    }

    private static String toolSummary(JSONObject tool) {
        String title = tool.optString("title").trim();
        if (title.isEmpty()) title = tool.optString("command").trim();
        if (title.isEmpty()) title = tool.optString("toolType", tool.optString("type")).trim();
        if (title.isEmpty()) return "";
        title = title.replace('\n', ' ').trim();
        if (title.length() > 120) title = title.substring(0, 117) + "...";
        String status = tool.optString("status").toLowerCase(Locale.ROOT);
        String state = "failed".equals(status) ? "失败" : "inprogress".equals(status) ? "进行中" : "完成";
        return "工具 (" + state + "): " + title;
    }
}
