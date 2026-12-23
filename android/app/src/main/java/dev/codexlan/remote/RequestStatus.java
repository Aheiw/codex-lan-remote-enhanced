package dev.codexlan.remote;

import org.json.JSONObject;
import java.util.ArrayList;
import java.util.Locale;

/** The proxy clock resets for each model request. The persistent clock spans the turn. */
final class RequestStatus {
    static String phase(JSONObject status) {
        int retries = status.optInt("autoRetries");
        switch (status.optString("phase")) {
            case "requesting": return "正在请求";
            case "waiting": return "等待上游返回";
            case "generating": return "正在生成";
            case "retrying": return "正在重试 ×" + Math.max(1, retries);
            default: return retries > 0 ? "正在重试 ×" + retries : "请求进行中";
        }
    }

    static int color(String phase) {
        switch (phase) {
            case "waiting": return 0xff60a5fa;
            case "retrying": return 0xfff97316;
            case "generating": return 0xff22c55e;
            default: return 0xfff59e0b;
        }
    }

    static String duration(long elapsedMs, boolean persistent) {
        long total = Math.max(0, elapsedMs / 1000);
        long minutes = total / 60, seconds = total % 60;
        if (persistent) return (minutes > 0 ? minutes + "分钟 " : "") + seconds + "秒";
        if (minutes == 0) return seconds + "s";
        return minutes + "m" + (seconds < 10 ? "0" : "") + seconds + "s";
    }

    static String modelAndTime(JSONObject request, long now) {
        ArrayList<String> parts = new ArrayList<>();
        String relay = request.optString("relayName").trim();
        if (!relay.isEmpty() && !ModelPresentation.isRouteId(relay)) parts.add(relay);
        String model = request.optString("model").trim();
        if (!model.equals(ModelPresentation.displayModel(model, ""))) model = ModelPresentation.name(model);
        if (!model.isEmpty()) parts.add(model);
        long start = request.optLong("startedAtMs");
        if (start > 0) parts.add(duration(now - start, false));
        return String.join(" · ", parts);
    }

    static String details(JSONObject request, long now) {
        ArrayList<String> lines = new ArrayList<>();
        lines.add(phase(request));
        lines.add(modelAndTime(request, now));
        long first = request.optLong("firstTokenMs");
        if (first > 0) lines.add(String.format(Locale.ROOT, "首 Token %.2f 秒", first / 1000d));
        if (request.optInt("attempts") > 0) lines.add("请求 " + request.optInt("attempts") + " 次 · 自动重试 " + request.optInt("autoRetries") + " 次");
        if (request.optLong("estimatedOutputTokens") > 0) lines.add("预计输出 " + request.optLong("estimatedOutputTokens") + " Token");
        if (request.optInt("additional") > 0) lines.add("另有 " + request.optInt("additional") + " 个并行请求");
        if (!request.optString("lastError").isEmpty()) lines.add("上次错误 " + request.optString("lastError"));
        return String.join("\n", lines);
    }

    static String metadata(JSONObject request, long now) {
        ArrayList<String> parts = new ArrayList<>();
        String identity = modelAndTime(request, now);
        if (!identity.isEmpty()) parts.add(identity);
        long estimate = request.optLong("estimatedOutputTokens");
        if ("generating".equals(request.optString("phase")) && estimate > 0) {
            String amount = estimate > 999 ? String.format(Locale.ROOT, "%.1fk", estimate / 1000.0) : Long.toString(estimate);
            parts.add("~" + amount + " tok");
        } else if (request.optInt("attempts") > 1) {
            parts.add("第 " + request.optInt("attempts") + " 次");
        }
        if (request.optInt("additional") > 0) parts.add("+" + request.optInt("additional"));
        return String.join(" · ", parts);
    }
}
