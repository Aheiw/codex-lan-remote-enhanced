package dev.codexlan.remote;

import java.math.BigDecimal;
import java.text.NumberFormat;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

final class UsagePresentation {
    static final String VIEW_TOKENS = "tokens";
    static final String VIEW_BALANCE = "balance";
    static final String SCOPE_ALL_TODAY = "all_today";
    static final String SCOPE_CHAT_TODAY = "chat_today";
    static final String SCOPE_CHAT_TOTAL = "chat_total";
    static final String GROUP_PROVIDER = "provider";
    static final String GROUP_MODEL = "model";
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

    static JSONObject statsForScope(JSONObject usageResponse, String scope) {
        if (usageResponse == null) return null;
        JSONObject root = usageResponse.optJSONObject("tokenStats");
        if (root == null) return null;
        if (SCOPE_CHAT_TODAY.equals(scope)) {
            JSONObject current = root.optJSONObject("currentThread");
            return current == null ? null : current.optJSONObject("today");
        }
        if (SCOPE_CHAT_TOTAL.equals(scope)) {
            JSONObject current = root.optJSONObject("currentThread");
            return current == null ? null : current.optJSONObject("total");
        }
        return root;
    }

    static String badgeText(JSONObject usageResponse, String scope) {
        String prefix = SCOPE_CHAT_TODAY.equals(scope) ? "今聊 "
            : SCOPE_CHAT_TOTAL.equals(scope) ? "本聊 "
            : "今日 ";
        JSONObject stats = statsForScope(usageResponse, scope);
        if (stats == null) return prefix + "--";
        return prefix + compactCount(stats.optLong("totalTokens"));
    }

    static String currentProvider(JSONObject usageResponse) {
        String provider = usageResponse == null ? "" : usageResponse.optString("currentProvider").trim();
        return ModelPresentation.isRouteId(provider) ? "" : provider;
    }

    static boolean isCodexProvider(String provider) {
        String normalized = provider == null ? "" : provider.trim().toLowerCase(Locale.ROOT);
        return normalized.equals("openai") || normalized.equals("codex") || normalized.equals("chatgpt");
    }

    static String balanceAmount(JSONObject balance) {
        if (balance == null || !(balance.opt("amount") instanceof Number)) return "";
        double value = balance.optDouble("amount");
        if (!Double.isFinite(value)) return "";
        String currency = balance.optString("currency");
        String symbol = "CNY".equals(currency) ? "¥" : "USD".equals(currency) ? "$" : currency + " ";
        int decimals = value != 0 && Math.abs(value) < 0.01 ? 6 : 2;
        return symbol + String.format(Locale.US, "%,." + decimals + "f", value);
    }

    static int remainingPercent(double usedPercent) {
        return (int) Math.max(0, Math.min(100, Math.round(100.0 - usedPercent)));
    }

    static String percentageBadgeText(JSONObject balance) {
        if (balance == null || !"percentage".equals(balance.optString("kind"))) return "";
        boolean hasDaily = balance.opt("dailyUsedPercent") instanceof Number && Double.isFinite(balance.optDouble("dailyUsedPercent"));
        boolean hasWeekly = balance.opt("weeklyUsedPercent") instanceof Number && Double.isFinite(balance.optDouble("weeklyUsedPercent"));
        if (hasDaily && hasWeekly) {
            return "日余 " + remainingPercent(balance.optDouble("dailyUsedPercent")) + "% · 周" + remainingPercent(balance.optDouble("weeklyUsedPercent")) + "%";
        }
        if (hasDaily) return "日余 " + remainingPercent(balance.optDouble("dailyUsedPercent")) + "%";
        if (hasWeekly) return "周余 " + remainingPercent(balance.optDouble("weeklyUsedPercent")) + "%";
        return "";
    }

    static String balanceErrorText(JSONObject balance) {
        if (balance == null || !"error".equals(balance.optString("kind"))) return "";
        int status = balance.optInt("status", 0);
        String code = balance.optString("code", "").trim();
        String message = balance.optString("message", "").trim();
        StringBuilder out = new StringBuilder();
        if (status > 0) out.append("HTTP ").append(status);
        if (!code.isEmpty()) {
            if (out.length() > 0) out.append(" · ");
            out.append(code);
        }
        if (!message.isEmpty()) {
            if (out.length() > 0) out.append("：");
            out.append(message);
        }
        return out.toString();
    }

    static String balanceBadgeText(JSONObject usageResponse) {
        String provider = currentProvider(usageResponse);
        JSONObject balance = usageResponse == null ? null : usageResponse.optJSONObject("balance");
        String amount = balanceAmount(balance);
        if (!amount.isEmpty()) return "余额 " + amount;
        String pct = percentageBadgeText(balance);
        if (!pct.isEmpty()) return pct;
        if (balance != null && "unlimited".equals(balance.optString("kind"))) return "Key 不限额";
        if (isCodexProvider(provider) || usageResponse != null && !usageResponse.has("currentProvider")) {
            JSONObject primary = usageResponse == null ? null : usageResponse.optJSONObject("primary");
            JSONObject secondary = usageResponse == null ? null : usageResponse.optJSONObject("secondary");
            float remaining = remaining(primary);
            if (remaining < 0) remaining = remaining(secondary);
            if (remaining >= 0) return "额度 " + Math.round(remaining) + "%";
        }
        if (provider.isEmpty()) return "余额 --";
        String shortName = provider.length() <= 8 ? provider : provider.substring(0, 7) + "…";
        return shortName + " --";
    }

    static List<JSONObject> aggregateModels(JSONArray providers) {
        Map<String, long[]> buckets = new LinkedHashMap<>();
        if (providers != null) {
            for (int i = 0; i < providers.length(); i++) {
                JSONObject provider = providers.optJSONObject(i);
                if (provider == null) continue;
                JSONArray models = provider.optJSONArray("models");
                if (models == null || models.length() == 0) {
                    String name = provider.optString("provider", "unknown");
                    accumulateModel(buckets, name, provider);
                    continue;
                }
                for (int j = 0; j < models.length(); j++) {
                    JSONObject model = models.optJSONObject(j);
                    if (model == null) continue;
                    String name = model.optString("model", "unknown");
                    accumulateModel(buckets, name, model);
                }
            }
        }
        List<JSONObject> list = new ArrayList<>(buckets.size());
        for (Map.Entry<String, long[]> entry : buckets.entrySet()) {
            long[] sums = entry.getValue();
            long input = sums[1];
            long cached = Math.min(sums[2], input);
            double hit = input > 0 ? Math.round(Math.min(100.0, (cached * 100.0) / input) * 10.0) / 10.0 : 0.0;
            try {
                list.add(new JSONObject()
                    .put("model", entry.getKey())
                    .put("totalTokens", sums[0])
                    .put("inputTokens", input)
                    .put("cachedInputTokens", cached)
                    .put("outputTokens", sums[3])
                    .put("calls", sums[4])
                    .put("cacheHitPercent", hit));
            } catch (Exception ignored) {}
        }
        list.sort((a, b) -> Long.compare(b.optLong("totalTokens"), a.optLong("totalTokens")));
        return list;
    }

    private static void accumulateModel(Map<String, long[]> buckets, String name, JSONObject source) {
        long[] sums = buckets.get(name);
        if (sums == null) {
            sums = new long[5];
            buckets.put(name, sums);
        }
        sums[0] += Math.max(0L, source.optLong("totalTokens"));
        sums[1] += Math.max(0L, source.optLong("inputTokens"));
        sums[2] += Math.max(0L, source.optLong("cachedInputTokens"));
        sums[3] += Math.max(0L, source.optLong("outputTokens"));
        sums[4] += Math.max(0L, source.optLong("calls"));
    }

    private static String contextCount(long tokens) {
        return BigDecimal.valueOf(tokens, 3).stripTrailingZeros().toPlainString() + "k";
    }

    static double contextPercent(JSONObject usage) {
        Object value = usage == null ? null : usage.opt("contextPercent");
        if (!(value instanceof Number number)) return Double.NaN;
        double percent = number.doubleValue();
        return percent >= 0 && percent <= 100 ? percent : Double.NaN;
    }

    private static long count(JSONObject usage, String key) {
        if (usage == null || !(usage.opt(key) instanceof Number number)) return -1;
        long value = number.longValue();
        return value >= 0 && value <= 9_007_199_254_740_991L && number.doubleValue() == value ? value : -1;
    }

    private static long contextUsed(JSONObject usage) {
        long used = count(usage, "contextUsed");
        // The gateway also uses zero with a null percentage for a missing last call.
        return used == 0 && contextPercent(usage) != 0 ? -1 : used;
    }

    private static String contextText(JSONObject usage) {
        double percent = contextPercent(usage);
        long used = contextUsed(usage);
        long limit = count(usage, "contextLimit");
        String ratio = Double.isFinite(percent) ? percentText(percent) : "";
        if (limit <= 0 || used < 0) return ratio;
        return contextCount(used) + "/" + contextCount(limit) + (ratio.isEmpty() ? "" : " (" + ratio + ")");
    }

    static String currentContextText(JSONObject usage, double livePercent) {
        // A newer live reading may only have a percentage, e.g. after compaction.
        if (Double.isFinite(livePercent) && livePercent != contextPercent(usage)) return "已用 " + percentText(livePercent);
        String context = contextText(usage);
        return context.isEmpty() ? "用量待确认" : "已用 " + context;
    }

    static String turnSummaryText(JSONObject usage) {
        return turnSummaryText(usage, true);
    }

    private static String turnSummaryText(JSONObject usage, boolean includeContext) {
        if (usage == null) return "";
        long total = usage.optLong("total");
        long input = usage.optLong("input");
        long output = usage.optLong("output");
        if (total <= 0 && input <= 0 && output <= 0) return "";
        long cached = usage.optLong("cached");
        long calls = usage.optLong("calls");
        long durationMs = usage.has("durationMs") && !usage.isNull("durationMs") ? usage.optLong("durationMs", -1) : -1;

        StringBuilder sb = new StringBuilder();
        sb.append("本轮调用合计 ").append(fullCount(total));
        sb.append(" · 输入 ").append(fullCount(input));
        sb.append(" · 输出 ").append(fullCount(output));
        sb.append(" · 缓存读 ").append(fullCount(cached));
        if (usage.has("cacheHitPercent") && !usage.isNull("cacheHitPercent")) {
            sb.append(" · 缓存命中率 ").append(percentText(usage.optDouble("cacheHitPercent")));
        }
        String context = includeContext ? contextText(usage) : "";
        if (!context.isEmpty()) sb.append(" · 上下文 ").append(context);
        if (calls > 0) sb.append(" · 调用 ").append(calls).append(" 次");
        if (durationMs >= 0) sb.append(" · 耗时 ").append(durationText(durationMs));
        return sb.toString();
    }

    private static String performanceText(JSONObject usage, boolean includeCache) {
        if (usage == null) return "";
        StringBuilder sb = new StringBuilder();
        long tps = usage.has("tps") && !usage.isNull("tps") ? usage.optLong("tps", -1) : -1;
        long ttftMs = usage.has("ttftMs") && !usage.isNull("ttftMs") ? usage.optLong("ttftMs", -1) : -1;
        if (tps > 0) sb.append(tps).append(" tok/s");
        if (ttftMs >= 0) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append("首 token ").append(durationText(ttftMs));
        }
        if (includeCache && usage.has("cacheHitPercent") && !usage.isNull("cacheHitPercent")) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append("缓存命中 ").append(percentText(usage.optDouble("cacheHitPercent")));
        }
        return sb.toString();
    }

    static String composerStatusText(JSONObject usage, double fallbackPercent) {
        String context = contextText(usage);
        if (Double.isFinite(fallbackPercent) && fallbackPercent != contextPercent(usage)) {
            context = context.isEmpty() ? percentText(fallbackPercent) : context + " · 当前 " + percentText(fallbackPercent);
        }
        String performance = performanceText(usage, true);
        if (context.isEmpty()) return performance;
        return "上下文 " + context + (performance.isEmpty() ? "" : " · " + performance);
    }

    static String contextDetails(JSONObject usage, double livePercent) {
        String current = currentContextText(usage, livePercent);
        String performance = performanceText(usage, false);
        boolean differentReading = Double.isFinite(livePercent) && livePercent != contextPercent(usage);
        String summary = turnSummaryText(usage, differentReading);
        return current + (performance.isEmpty() ? "" : "\n" + performance) + (summary.isEmpty() ? "" : "\n" + summary);
    }

    static String contextChange(JSONObject thread) {
        if (thread == null || thread.optBoolean("metadataOnly") || thread.optBoolean("historyPending")) return "";
        JSONArray turns = thread.optJSONArray("turns");
        if (turns == null || turns.length() < 2) return "";
        JSONObject previous = turns.optJSONObject(turns.length() - 2);
        JSONObject latest = turns.optJSONObject(turns.length() - 1);
        if (previous == null || latest == null || !"completed".equals(previous.optString("status"))
                || !(previous.opt("id") instanceof String beforeId) || beforeId.isEmpty()
                || !(latest.opt("id") instanceof String afterId) || afterId.isEmpty() || beforeId.equals(afterId)) return "";
        JSONArray order = thread.optJSONArray(thread.optBoolean("historyPartial") ? "recentTurnOrder" : "turnOrder");
        if (order != null && (order.length() < 2 || !beforeId.equals(order.opt(order.length() - 2))
                || !afterId.equals(order.opt(order.length() - 1)))) return "";
        JSONObject before = previous.optJSONObject("usage"), after = latest.optJSONObject("usage");
        long first = contextUsed(before), last = contextUsed(after), limit = count(after, "contextLimit");
        if (first < 0 || last < 0 || limit <= 0 || limit != count(before, "contextLimit")
                || !(after.opt("model") instanceof String model) || model.trim().isEmpty() || "unknown".equalsIgnoreCase(model)
                || !model.equals(before.opt("model")) || !after.optString("provider").equals(before.optString("provider"))) return "";
        long change = last - first;
        String delta = change == 0 ? "持平" : (change > 0 ? "+" : "") + contextCount(change);
        return "最近两轮 " + contextCount(first) + " → " + contextCount(last) + "（" + delta + "）";
    }

    static String compactionText(JSONObject tasks) {
        JSONObject compact = tasks == null ? null : tasks.optJSONObject("compaction");
        if (compact == null) return "";
        String status = compact.optString("status");
        long time = count(compact, "completedAtMs");
        if ("completed".equals(status) && time >= 1_000_000_000_000L && time < 10_000_000_000_000L
                && compact.opt("turnId") instanceof String id && !id.isEmpty()) {
            return "最近压缩 " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(new Date(time));
        }
        return "最近压缩 · " + TaskPanel.status(status);
    }

    static String contextOverview(JSONObject thread) {
        JSONObject tasks = thread == null ? null : thread.optJSONObject("tasks");
        String details = contextDetails(latestTurnUsage(thread), contextPercent(tasks));
        String change = contextChange(thread);
        String compact = compactionText(tasks);
        return details + (change.isEmpty() ? "" : "\n\n" + change) + (compact.isEmpty() ? "" : "\n" + compact);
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
        if (phase == SessionService.ConnectionPhase.ERROR) return "error";
        if (phase == SessionService.ConnectionPhase.WAITING || phase == SessionService.ConnectionPhase.PAUSED) return "offline";
        if (phase == SessionService.ConnectionPhase.CONNECTING) return "waiting";
        if (state == null) return "connecting";
        if (!state.optBoolean("online")) return "offline";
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
