package dev.codexlan.remote;

import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

final class ConversationStatus {
    private ConversationStatus() {}

    enum Task {
        APPROVAL("等待审批"), ANSWER("等待回答"), RUNNING("执行中"), FAILED("执行失败"), UNREAD("已完成未读"), NONE("");
        final String label;
        Task(String label) { this.label = label; }
    }

    private static boolean pending(JSONArray requests) {
        for (int i = 0; requests != null && i < requests.length(); i++) {
            JSONObject request = requests.optJSONObject(i);
            if (request != null && !request.optBoolean("submitting")) return true;
        }
        return false;
    }

    static String dismissalKey(String computer, String chat, JSONObject request) {
        return Digests.sha256(computer + ":" + chat + ":" + request.optString("turnId") + ":" + request.optString("id"));
    }

    static boolean stillPending(JSONObject thread, String chat, String field, JSONObject expected) {
        if (thread == null || !chat.equals(thread.optString("id")) || !thread.optBoolean("ready")
                || !thread.optBoolean("writable", true) || thread.optBoolean("ownerPending")
                || expected.isNull("id") || expected.optBoolean("submitting")) return false;
        JSONArray requests = thread.optJSONArray(field);
        for (int i = 0; requests != null && i < requests.length(); i++) {
            JSONObject request = requests.optJSONObject(i);
            if (request == null || request.optBoolean("submitting") || !expected.opt("id").equals(request.opt("id"))) continue;
            // The same request ID can be reused on a different turn or with different details.
            return request == expected || expected.toString().equals(request.toString());
        }
        return false;
    }

    static Task signal(JSONObject thread) {
        return signal(thread, "", java.util.Collections.emptySet());
    }

    // Copy only a display signal to the catalog, never the approval payload or transcript.
    static Task signal(JSONObject thread, String computer, Set<String> dismissed) {
        if (!thread.optBoolean("ready") || thread.optBoolean("ownerPending")) return Task.NONE;
        if (pending(thread.optJSONArray("approvals"))) return Task.APPROVAL;
        JSONArray questions = thread.optJSONArray("questions");
        if (questions != null && !MobileState.activeTurnId(thread).isEmpty()) {
            for (int i = 0; i < questions.length(); i++) {
                JSONObject question = questions.optJSONObject(i);
                if (question != null && !question.optBoolean("submitting") && (dismissed.isEmpty()
                        || !dismissed.contains(dismissalKey(computer, thread.optString("id"), question)))) return Task.ANSWER;
            }
        }
        if (!MobileState.terminalStatusReady(thread) || workingWhenReady(thread)) return Task.NONE;
        JSONArray turns = thread.optJSONArray("turns");
        JSONObject last = turns == null ? null : turns.optJSONObject(turns.length() - 1);
        if ("systemError".equals(thread.optString("runtimeStatus")) || last != null
                && ("failed".equals(last.optString("status")) || !last.optString("failureReason").isEmpty())) {
            return Task.FAILED;
        }
        return Task.NONE;
    }

    static Task task(JSONObject row, boolean running, boolean unread) {
        String signal = row.optString("taskSignal");
        if (Task.APPROVAL.name().equals(signal)) return Task.APPROVAL;
        if (Task.ANSWER.name().equals(signal)) return Task.ANSWER;
        if (running) return Task.RUNNING;
        if (Task.FAILED.name().equals(signal)) return Task.FAILED;
        return unread ? Task.UNREAD : Task.NONE;
    }

    static String emptyOverview(boolean online, boolean legacy, boolean checking, boolean incomplete) {
        if (!online) return "离线，暂无可显示的任务";
        if (legacy) return "暂无实时任务";
        if (checking) return "正在查询任务状态…";
        if (incomplete) return "部分任务状态暂不可用";
        return "暂无待处理任务";
    }

    static String overviewSummary(int count, boolean filtered, boolean online, boolean legacy,
            boolean checking, boolean incomplete) {
        String scope = filtered ? "匹配" : "全部工作区";
        if (!online) return scope + " · 离线";
        if (legacy) return scope + " · 仅实时状态";
        if (checking) return scope + " · 查询中…";
        if (incomplete) return scope + " · 状态不全";
        return scope + " · " + count + " 项";
    }

    static boolean working(JSONObject row) {
        return row != null && row.optBoolean("ready", true) && workingWhenReady(row);
    }

    static boolean workingWhenReady(JSONObject row) {
        if (row.optBoolean("ownerWorking") || row.optJSONObject("requestStatus") != null) return true;
        if (row.has("activeTurnId")) {
            String activeTurnId = row.optString("activeTurnId").trim();
            return !activeTurnId.isEmpty() && !"null".equals(activeTurnId);
        }
        return "active".equals(row.optString("runtimeStatus"));
    }

    static boolean working(JSONObject row, String selected, java.util.Map<String,Boolean> confirmed) {
        String id = row.optString("id");
        return working(row, id.equals(selected), confirmed.get(id));
    }

    static boolean working(JSONObject row, boolean selected, Boolean active) {
        if (selected && row.optBoolean("ready")) {
            if (row.optBoolean("historyPending") || row.optBoolean("metadataOnly") || row.optBoolean("ownerPending")
                    || !row.has("activeTurnId") && !row.has("runtimeStatus")) {
                return workingWhenReady(row) || Boolean.TRUE.equals(active);
            }
            return workingWhenReady(row);
        }
        return Boolean.TRUE.equals(active);
    }
}
