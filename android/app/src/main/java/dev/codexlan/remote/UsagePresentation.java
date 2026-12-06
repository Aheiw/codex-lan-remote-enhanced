package dev.codexlan.remote;

import java.text.NumberFormat;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

final class UsagePresentation {
    static float remaining(JSONObject window) {
        Object value = window == null ? null : window.opt("remainingPercent");
        if (!(value instanceof Number)) return -1;
        double number = ((Number) value).doubleValue();
        return Double.isFinite(number) && number >= 0 && number <= 100 ? (float) number : -1;
    }

    static String period(JSONObject window, String fallback) {
        long minutes = window == null ? 0 : window.optLong("windowDurationMins");
        if (minutes <= 0) return fallback;
        if (minutes % 1440 == 0) return (minutes / 1440) + " 天";
        if (minutes % 60 == 0) return (minutes / 60) + " 小时";
        return minutes + " 分钟";
    }

    static String percent(JSONObject window) {
        float value = remaining(window);
        return value < 0 ? "暂不可用" : Math.round(value) + "% 剩余";
    }

    static String compactCount(long value) {
        long safe = Math.max(0L, value);
        if (safe >= 1_000_000_000L) return trimDecimal(safe / 1_000_000_000.0) + "B";
        if (safe >= 1_000_000L) return trimDecimal(safe / 1_000_000.0) + "M";
        if (safe >= 1_000L) return trimDecimal(safe / 1_000.0) + "K";
        return String.valueOf(safe);
    }

    private static String trimDecimal(double value) {
        String text = String.format(Locale.US, value >= 100 ? "%.0f" : value >= 10 ? "%.1f" : "%.2f", value);
        if (text.contains(".")) {
            text = text.replaceAll("0+$", "").replaceAll("\\.$", "");
        }
        return text;
    }

    static String fullCount(long value) {
        return NumberFormat.getIntegerInstance(Locale.US).format(Math.max(0L, value));
    }

    static String durationText(long ms) {
        if (ms < 0) return "";
        if (ms < 1000) return ms + "ms";
        if (ms < 60_000) return String.format(Locale.US, "%.1fs", ms / 1000.0);
        return String.format(Locale.US, "%.1fmin", ms / 60_000.0);
    }

    static String percentText(double value) {
        return String.format(Locale.US, "%.1f%%", Math.max(0.0, Math.min(100.0, value)));
    }

    static String todayBadgeText(JSONObject usageResponse) {
        if (usageResponse == null) return "今日 --";
        JSONObject stats = usageResponse.optJSONObject("tokenStats");
        if (stats == null) return "今日 --";
        return "今日 " + compactCount(stats.optLong("totalTokens"));
    }

    static String turnSummaryText(JSONObject usage) {
        if (usage == null) return "";
        long total = usage.optLong("total");
        long input = usage.optLong("input");
        long output = usage.optLong("output");
        if (total <= 0 && input <= 0 && output <= 0) return "";
        long cached = usage.optLong("cached");
        long calls = usage.optLong("calls");
        long durationMs = usage.has("durationMs") && !usage.isNull("durationMs") ? usage.optLong("durationMs", -1) : -1;
        long ctxUsed = usage.optLong("contextUsed");
        long ctxLimit = usage.optLong("contextLimit");

        StringBuilder sb = new StringBuilder();
        sb.append("本轮调用合计 ").append(fullCount(total));
        sb.append(" · 输入 ").append(fullCount(input));
        sb.append(" · 输出 ").append(fullCount(output));
        sb.append(" · 缓存读 ").append(fullCount(cached));
        if (usage.has("cacheHitPercent") && !usage.isNull("cacheHitPercent")) {
            sb.append(" · 缓存命中率 ").append(percentText(usage.optDouble("cacheHitPercent")));
        }
        if (ctxLimit > 0 && ctxUsed > 0) {
            sb.append(" · 上下文 ").append(fullCount(ctxUsed)).append("/").append(fullCount(ctxLimit));
            if (usage.has("contextPercent") && !usage.isNull("contextPercent")) {
                sb.append(" (").append(percentText(usage.optDouble("contextPercent"))).append(")");
            }
        }
        if (calls > 0) sb.append(" · 调用 ").append(calls).append(" 次");
        if (durationMs >= 0) sb.append(" · 耗时 ").append(durationText(durationMs));
        return sb.toString();
    }

    static String composerStatusText(JSONObject usage) {
        if (usage == null) return "";
        StringBuilder sb = new StringBuilder();
        long tps = usage.has("tps") && !usage.isNull("tps") ? usage.optLong("tps", -1) : -1;
        long ttftMs = usage.has("ttftMs") && !usage.isNull("ttftMs") ? usage.optLong("ttftMs", -1) : -1;
        if (tps > 0) sb.append(tps).append(" tok/s");
        if (ttftMs >= 0) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append("首 token ").append(durationText(ttftMs));
        }
        if (usage.has("cacheHitPercent") && !usage.isNull("cacheHitPercent")) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append("缓存命中 ").append(percentText(usage.optDouble("cacheHitPercent")));
        }
        if (usage.has("contextPercent") && !usage.isNull("contextPercent")) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append("上下文 ").append(percentText(usage.optDouble("contextPercent")));
        }
        return sb.toString();
    }

    static JSONObject latestTurnUsage(JSONObject thread) {
        if (thread == null) return null;
        JSONArray turns = thread.optJSONArray("turns");
        if (turns == null) return null;
        for (int i = turns.length() - 1; i >= 0; i--) {
            JSONObject turn = turns.optJSONObject(i);
            if (turn == null) continue;
            JSONObject usage = turn.optJSONObject("usage");
            if (usage != null && (usage.optLong("total") > 0 || usage.optLong("input") > 0 || usage.optLong("output") > 0)) {
                return usage;
            }
        }
        return null;
    }

    static String connection(JSONObject state, JSONObject thread, SessionService.ConnectionPhase phase) {
        if (state == null) return "connecting";
        if (!state.optBoolean("online")) return phase == SessionService.ConnectionPhase.ERROR ? "error" : "offline";
        if (thread == null || !thread.optBoolean("ready")) return "waiting";
        if ((thread.optJSONArray("approvals") != null && thread.optJSONArray("approvals").length() > 0)
            || (thread.optJSONArray("questions") != null && thread.optJSONArray("questions").length() > 0)) {
            return "waiting";
        }
        return MobileState.activeTurnId(thread).isEmpty() ? "connected" : "busy";
    }

    static String connection(JSONObject state, JSONObject thread, String message) {
        SessionService.ConnectionPhase phase = message != null && (message.contains("中断") || message.contains("失败") || message.contains("无法"))
            ? SessionService.ConnectionPhase.ERROR
            : SessionService.ConnectionPhase.IDLE;
        return connection(state, thread, phase);
    }
}
