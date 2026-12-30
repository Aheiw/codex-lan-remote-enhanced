package dev.codexlan.remote;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.function.LongSupplier;

/** Process-local observations. No identifiers, request bodies, throwable messages or persisted samples. */
final class ConnectionQuality {
    private static final String UNKNOWN = "未知";
    // Even a negotiated long poll may take 45 s. A stale reader is not evidence of a live desktop.
    private static final long FRESH_MS = 60_000;
    private final LongSupplier clock;

    record Snapshot(String mode, String sync, String signal, String frame, String command, String select,
                    String create, String rtt, String upload, String download, String reconnect, String failure) {}

    private record Sample(String value, long at) {}
    private String mode = UNKNOWN, sync = UNKNOWN, signal = UNKNOWN, frame = UNKNOWN;
    private long syncAt = -1, signalAt = -1, frameAt = -1, resetAt = -1;
    private Sample command, select, create, upload, download, failure, reconnect;
    private boolean pendingFailure, liveReady;

    ConnectionQuality(LongSupplier clock) {
        this.clock = clock;
    }

    synchronized void reset() {
        resetAt = clock.getAsLong();
        mode = sync = signal = frame = UNKNOWN;
        syncAt = signalAt = frameAt = -1;
        command = select = create = upload = download = failure = reconnect = null;
        pendingFailure = liveReady = false;
    }

    synchronized void state(String domain, String state) {
        if ("network".equals(domain)) {
            String next = switch (state == null ? "" : state) {
                case "lan" -> "局域网";
                case "easytier" -> "EasyTier";
                case "natpierce" -> "皎月连";
                default -> UNKNOWN;
            };
            if (!UNKNOWN.equals(mode) && !next.equals(mode)) reset();
            mode = next;
        } else if ("sync".equals(domain)) {
            liveReady = "ready".equals(state) || "ready_history_pending".equals(state);
            sync = switch (state == null ? "" : state) {
                case "waiting_catalog" -> "等待会话列表";
                case "waiting_chat" -> "等待所选聊天";
                case "locating_chat" -> "正在定位桌面聊天";
                case "subscribing" -> "正在建立实时订阅";
                case "waiting_snapshot" -> "等待桌面快照";
                case "syncing_history" -> "正在同步历史";
                case "waiting_live" -> "等待桌面实时状态";
                case "retrying" -> "正在重试同步";
                case "bridge_retry" -> "桌面实时桥未就绪";
                case "disconnected" -> "桌面实时连接中断";
                case "ready_history_pending" -> "实时已就绪，历史待补齐";
                case "ready" -> "实时已就绪";
                case "offline" -> "离线";
                case "failed" -> "同步失败";
                default -> UNKNOWN;
            };
            syncAt = clock.getAsLong();
        }
    }

    synchronized void frame(boolean streaming, String kind) {
        frameAt = signalAt = clock.getAsLong();
        signal = streaming ? "流式响应" : "轮询响应";
        frame = "full".equals(kind) ? "完整快照" : "delta".equals(kind) ? "增量更新" : UNKNOWN;
        pendingFailure = false;
    }

    synchronized void heartbeat() {
        signalAt = clock.getAsLong();
        signal = "流式心跳";
        // A heartbeat can keep an observed state fresh, but cannot restore an expired one.
        if (fresh(signalAt)) syncAt = signalAt;
    }

    private boolean fresh(long now) {
        return syncAt >= 0 && now >= syncAt && now - syncAt <= FRESH_MS;
    }

    // Only completed interactive POSTs. Never substitute poll waits or receipt lookups for latency.
    synchronized void request(String method, String route, String stage, int status, String outcome, long millis) {
        if (!"POST".equals(method) || !"complete".equals(stage) || status != 200 || !"ok".equals(outcome)
                || millis < 0) return;
        long now = clock.getAsLong();
        if (resetAt >= 0 && millis > now - resetAt) return;
        switch (route == null ? "" : route) {
            case "/v1/command" -> command = latency(millis, now);
            case "/v1/select" -> select = latency(millis, now);
            case "/v1/threads/new" -> create = latency(millis, now);
        }
    }

    private static Sample latency(long millis, long now) {
        return new Sample(millis == 0 ? "<1 ms" : millis + " ms", now);
    }

    synchronized void transfer(boolean uploading, long total, long offset, long elapsedNanos, int retries) {
        if (offset < 0 || offset >= total || elapsedNanos <= 0 || retries < 0) return;
        long now = clock.getAsLong();
        if (resetAt >= 0 && elapsedNanos / 1_000_000 > now - resetAt) return;
        double rate = (total - offset) * 1_000_000_000.0 / elapsedNanos;
        String speed = rate >= 1024 * 1024 ? formatRate(rate / (1024 * 1024), 2) + " MiB/s"
            : rate >= 1024 ? formatRate(rate / 1024, 1) + " KiB/s"
            : rate < 1 ? "<1 B/s" : (long)rate + " B/s";
        Sample result = new Sample(speed + (offset > 0 ? " · 续传" : "")
            + (retries > 0 ? " · 重试 " + retries + " 次" : ""), now);
        if (uploading) upload = result;
        else download = result;
    }

    static String formatRate(double value, int decimals) {
        return BigDecimal.valueOf(value).setScale(decimals, RoundingMode.HALF_UP).toPlainString();
    }

    enum Failure {
        TIMEOUT("请求超时"), DNS("地址解析失败"), NO_ROUTE("网络不可达"), CONNECT("连接失败"),
        CERTIFICATE("证书验证失败"), TLS("TLS 通信异常"), INTERRUPTED("连接中断"), IO("读写异常"),
        AUTH("未获授权"), DENIED("访问被拒绝"), LIMITED("请求受限"), SERVER("电脑服务异常"),
        FORMAT("同步数据格式异常"), SNAPSHOT("需要完整快照"), OTHER(UNKNOWN);

        final String label;
        Failure(String label) { this.label = label; }

        static Failure http(int status) {
            return switch (status) {
                case 401 -> AUTH;
                case 403 -> DENIED;
                case 408 -> TIMEOUT;
                case 429 -> LIMITED;
                default -> status >= 500 && status < 600 ? SERVER : OTHER;
            };
        }

        static Failure transport(Throwable cause) {
            Failure result = OTHER;
            for (int i = 0; i < 8 && cause != null; i++, cause = cause.getCause()) {
                if (cause instanceof java.security.cert.CertificateException
                        || cause instanceof javax.net.ssl.SSLPeerUnverifiedException) return CERTIFICATE;
                if (cause instanceof java.net.SocketTimeoutException) return TIMEOUT;
                if (cause instanceof java.net.UnknownHostException) return DNS;
                if (cause instanceof java.net.NoRouteToHostException) return NO_ROUTE;
                if (cause instanceof java.net.ConnectException) return CONNECT;
                if (cause instanceof java.net.SocketException || cause instanceof java.io.EOFException) result = INTERRUPTED;
                else if (cause instanceof javax.net.ssl.SSLException && result != INTERRUPTED) result = TLS;
                else if (cause instanceof java.io.IOException && result == OTHER) result = IO;
            }
            return result;
        }
    }

    synchronized void failed(Failure reason) {
        failure = new Sample(reason.label, clock.getAsLong());
        pendingFailure = true;
        liveReady = false;
        sync = UNKNOWN;
    }

    synchronized void reconnect() {
        if (!pendingFailure) return;
        reconnect = failure;
        pendingFailure = false;
    }

    synchronized Snapshot snapshot(boolean connected) {
        long now = clock.getAsLong();
        String stage = fresh(now) && (!liveReady || connected) ? sync : UNKNOWN;
        // No transport-level RTT source. HTTP operations include application work and TLS.
        return new Snapshot(mode, stage, recent(signal, signalAt, now), recent(frame, frameAt, now),
            recent(command, now), recent(select, now), recent(create, now), UNKNOWN,
            recent(upload, now), recent(download, now), recent(reconnect, now), recent(failure, now));
    }

    private static String recent(Sample sample, long now) {
        return sample == null ? UNKNOWN : recent(sample.value, sample.at, now);
    }

    private static String recent(String value, long at, long now) {
        if (at < 0 || now < at || UNKNOWN.equals(value)) return UNKNOWN;
        long seconds = (now - at) / 1000;
        String age = seconds < 1 ? "刚刚" : seconds < 60 ? seconds + " 秒前"
            : seconds < 3600 ? seconds / 60 + " 分钟前" : seconds / 3600 + " 小时前";
        return value + " · " + age;
    }
}
