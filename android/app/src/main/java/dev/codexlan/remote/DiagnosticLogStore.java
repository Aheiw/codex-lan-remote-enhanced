package dev.codexlan.remote;

import java.io.ByteArrayOutputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

final class DiagnosticLogStore {
    static final int MAX_LOG_BYTES = 256 * 1024;
    static final int MAX_RECENT_EVENTS = 64;
    private static final int MAX_STACK_FRAMES = 80;
    private static final Set<String> EVENTS = new HashSet<>(Arrays.asList(
        "diagnostics.started",
        "render.stream.patch",
        "render.stream.plan_create",
        "natpierce_punch_start",
        "natpierce_punch_endpoint_ready",
        "natpierce_punch_failed",
        "main_thread.recovered",
        "chat.selected",
        "sync.route_changed",
        "sync.foreground",
        "sync.confirm",
        "sync.stream_open",
        "sync.stream_fallback",
        "sync.snapshot_required",
        "sync.tunnel_kept",
        "sync.vpn_restore",
        "sync.vpn_start_restricted",
        "obsidian.vpn_restore",
        "easytier.vpn_revoked",
        "natpierce.vpn_revoked",
        "obsidian.bridge_unavailable",
        "obsidian.tls_interrupted",
        "obsidian.connect_failed",
        "obsidian.connect_retry",
        "obsidian.handshake_failed",
        "obsidian.connect_timeout",
        "obsidian.socket_failed",
        "activity.created",
        "activity.started",
        "activity.resumed",
        "activity.paused",
        "activity.stopped",
        "activity.destroyed"
    ));
    private static final Set<String> PHASES = new HashSet<>(Arrays.asList(
        "chat.create.request",
        "chat.create.apply",
        "chat.create.sync",
        "sync.restore_history",
        "sync.await_desktop_ready",
        "sync.select_chat",
        "sync.state_poll",
        "sync.catalog_fetch",
        "sync.history_fetch",
        "render.build_rows",
        "render.apply_rows"
    ));
    private static final Set<String> REQUEST_METHODS = new HashSet<>(Arrays.asList(
        "GET", "POST", "PUT", "DELETE"
    ));
    private static final Set<String> REQUEST_STAGES = new HashSet<>(Arrays.asList(
        "source", "connect", "write", "response", "read", "parse", "complete"
    ));
    private static final Set<String> REQUEST_OUTCOMES = new HashSet<>(Arrays.asList(
        "ok", "socket_timeout", "connect_failed", "dns_failed", "tls_failed",
        "invalid_json", "io_interrupted", "io_failed", "request_failed", "send_stalled"
    ));
    private static final java.util.regex.Pattern UPLOAD = java.util.regex.Pattern.compile(
        "UPLOAD bytes=[0-9]{1,19} duration_ms=[0-9]{1,19} bytes_per_second=[0-9]{1,19} retries=[0-9]{1,10} resumed=(true|false)");
    private static final Set<String> REQUEST_PATHS = new HashSet<>(Arrays.asList(
        "/v1/threads",
        "/v1/thread-status",
        "/v1/history",
        "/v1/state",
        "/v1/select",
        "/v1/info",
        "/v1/pair",
        "/v1/lan-connect",
        "/v1/session",
        "/v1/threads/new",
        "/v1/threads/rename",
        "/v1/threads/pin",
        "/v1/threads/archive",
        "/v1/threads/delete",
        "/v1/command",
        "/v1/usage",
        "/v1/file",
        "/v1/upload",
        "/v1/upload/chunk",
        "/v1/computer-files/list",
        "/v1/computer-files/attach",
        "/v1/prompts",
        "/v1/prompts/activate",
        "/v1/prompts/disable",
        "/v1/prompts/delete",
        "/v1/prompts/save",
        "/v1/prompts/builtin-reset",
        "/v1/prompts/builtin-override",
        "/v1/models",
        "/v1/tool-detail"
    ));
    private static final Set<String> ACTIVITIES = new HashSet<>(Arrays.asList(
        "MainActivity",
        "NatPierceActivity",
        "PairingScanActivity"
    ));

    private final File file;
    private final File previousFile;
    private final int maxBytes;
    private final int segmentBytes;
    private final ArrayDeque<String> recentEvents = new ArrayDeque<>();
    private final Object memoryLock = new Object();
    private final Object ioLock = new Object();
    private volatile String lastFailure = "";
    private volatile String lastUpload = "";

    DiagnosticLogStore(File file) {
        this(file, MAX_LOG_BYTES);
    }

    DiagnosticLogStore(File file, int maxBytes) {
        if (maxBytes < 1024) throw new IllegalArgumentException("maxBytes must be at least 1024");
        this.file = file;
        this.previousFile = new File(file.getPath() + ".previous");
        this.maxBytes = maxBytes;
        this.segmentBytes = maxBytes / 2;
    }

    void appendEvent(String event) throws IOException {
        appendRecord(noteEvent(event));
    }

    void appendActivityEvent(String phase, String activityName) throws IOException {
        appendRecord(noteActivityEvent(phase, activityName));
    }

    String noteEvent(String event) {
        if (!EVENTS.contains(event)) return null;
        return remember("EVENT " + event, true);
    }

    String noteActivityEvent(String phase, String activityName) {
        if (!ACTIVITIES.contains(activityName)) activityName = "OtherActivity";
        if (!Arrays.asList("created", "started", "resumed", "paused", "stopped", "destroyed").contains(phase)) return null;
        return remember("EVENT activity." + phase + "." + activityName, true);
    }

    String noteState(String domain, String state) {
        if (!validState(domain, state)) return null;
        return remember("STATE " + domain + "=" + state, true);
    }

    String notePhase(String phase, long durationMillis) {
        if (!PHASES.contains(phase)) return null;
        return remember("PHASE " + phase + " duration_ms=" + Math.max(0, durationMillis), !phase.startsWith("render."));
    }

    String noteRequest(String method, String path, String stage, int status, String outcome, long durationMillis) {
        if (!REQUEST_METHODS.contains(method)) return null;
        String safePath = safeRequestPath(path);
        if (safePath == null || !REQUEST_STAGES.contains(stage)
            || !validOutcome(outcome, status)) return null;
        if (status < -1 || status > 999) return null;
        // A 200 response can still fail while reading or parsing the body.
        if ("ok".equals(outcome) && status >= 200 && status < 300 && durationMillis < 1000) return null;
        return remember(
            "REQUEST method=" + method
                + " path=" + safePath
                + " stage=" + stage
                + " status=" + status
                + " outcome=" + outcome
                + " duration_ms=" + Math.max(0, durationMillis),
            true
        );
    }

    private static boolean validOutcome(String outcome, int status) {
        return REQUEST_OUTCOMES.contains(outcome) || status >= 400 && ("http_" + status).equals(outcome);
    }

    String noteUpload(long total, long initialOffset, long durationMillis, int retries) {
        if (initialOffset < 0 || initialOffset >= total || durationMillis <= 0 || retries < 0) return null;
        long bytes = total - initialOffset;
        return remember("UPLOAD bytes=" + bytes + " duration_ms=" + durationMillis
            + " bytes_per_second=" + (long)(bytes * 1000.0 / durationMillis)
            + " retries=" + retries + " resumed=" + (initialOffset > 0), true);
    }

    String recentTransferSummary() { return lastFailure + lastUpload; }

    static String safeRequestPath(String path) {
        if (path == null) return null;
        int query = path.indexOf('?');
        String route = query < 0 ? path : path.substring(0, query);
        return REQUEST_PATHS.contains(route) ? route : null;
    }

    List<String> recentEvents() {
        synchronized (memoryLock) {
            return new ArrayList<>(recentEvents);
        }
    }

    void appendRecord(String record) throws IOException {
        if (record == null) return;
        synchronized (ioLock) {
            appendLine(record);
        }
    }

    void appendCrash(Throwable error) throws IOException {
        appendCrash(error, recentEvents());
    }

    void appendCrash(Throwable error, List<String> recent) throws IOException {
        StringBuilder entry = new StringBuilder("UNCAUGHT_EXCEPTION\n");
        Throwable cause = error;
        int causeDepth = 0;
        int frameCount = 0;
        while (cause != null && causeDepth < 4 && frameCount < MAX_STACK_FRAMES) {
            entry.append("type=").append(cause.getClass().getName()).append('\n');
            StackTraceElement[] frames = cause.getStackTrace();
            for (StackTraceElement frame : frames) {
                if (frameCount++ >= MAX_STACK_FRAMES) break;
                entry.append("  at ").append(frame.getClassName()).append('#')
                    .append(frame.getMethodName()).append('(')
                    .append(frame.getFileName() == null ? "Unknown Source" : frame.getFileName());
                if (frame.getLineNumber() >= 0) entry.append(':').append(frame.getLineNumber());
                entry.append(")\n");
            }
            cause = cause.getCause();
            causeDepth++;
        }
        appendWithRecent(entry.toString(), recent);
    }

    void appendMainThreadStall(long durationMillis, StackTraceElement[] frames) throws IOException {
        appendMainThreadStall(durationMillis, frames, recentEvents());
    }

    void appendMainThreadStall(
        long durationMillis,
        StackTraceElement[] frames,
        List<String> recent
    ) throws IOException {
        StringBuilder entry = new StringBuilder("MAIN_THREAD_STALL\n")
            .append("duration_ms=").append(Math.max(0, durationMillis)).append('\n')
            .append("note=watchdog_sample_not_android_anr_trace\n");
        int count = Math.min(frames == null ? 0 : frames.length, MAX_STACK_FRAMES);
        for (int i = 0; i < count; i++) {
            StackTraceElement frame = frames[i];
            entry.append("  at ").append(frame.getClassName()).append('#')
                .append(frame.getMethodName()).append('(')
                .append(frame.getFileName() == null ? "Unknown Source" : frame.getFileName());
            if (frame.getLineNumber() >= 0) entry.append(':').append(frame.getLineNumber());
            entry.append(")\n");
        }
        appendWithRecent(entry.toString(), recent);
    }

    void appendSystemAnrWithoutTrace(long timestampMillis) throws IOException {
        appendWithRecent("SYSTEM_ANR_EXIT\nexit_timestamp_ms=" + Math.max(0, timestampMillis)
            + "\nmain_trace=unavailable\n", recentEventsAtOrBefore(timestampMillis));
    }

    boolean appendSystemAnrTrace(InputStream trace, long timestampMillis) throws IOException {
        if (trace == null) return false;
        StringBuilder entry = new StringBuilder("SYSTEM_ANR_TRACE\n")
            .append("exit_timestamp_ms=").append(Math.max(0, timestampMillis)).append('\n');
        int charactersRead = 0;
        int frames = 0;
        boolean inMainThread = false;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(trace, StandardCharsets.UTF_8))) {
            String line;
            while (charactersRead < 256 * 1024 && (line = reader.readLine()) != null) {
                charactersRead += line.length();
                String trimmed = line.trim();
                if (!inMainThread) {
                    if (trimmed.startsWith("\"main\" ")) {
                        inMainThread = true;
                        entry.append("thread=main\n");
                    }
                    continue;
                }
                if (trimmed.startsWith("\"") && (trimmed.contains(" prio=") || trimmed.contains(" tid="))) break;
                if (line.matches("^\\s+at [A-Za-z0-9_.$<>]+\\((?:[A-Za-z0-9_.$:-]{1,160}|Native method|Native Method|Unknown Source)\\)$")) {
                    entry.append(line.trim()).append('\n');
                    if (++frames >= MAX_STACK_FRAMES) break;
                }
            }
        }
        if (frames == 0) return false;
        appendWithRecent(entry.toString(), recentEventsAtOrBefore(timestampMillis));
        return true;
    }

    private List<String> recentEventsAtOrBefore(long timestampMillis) {
        if (timestampMillis <= 0) return new ArrayList<>();
        List<String> recent = recentEvents();
        List<String> beforeExit = new ArrayList<>(recent.size());
        for (String line : recent) {
            int separator = line.indexOf(' ');
            if (separator <= 0) continue;
            try {
                // ApplicationExitInfo timestamps have millisecond precision.
                if (Instant.parse(line.substring(0, separator)).toEpochMilli() <= timestampMillis) {
                    beforeExit.add(line);
                }
            } catch (Exception invalidTimestamp) {
                // Invalid in-memory records cannot provide trustworthy ANR context.
            }
        }
        return beforeExit;
    }

    void writeTo(OutputStream output) throws IOException {
        output.write(readAll());
    }

    byte[] readAll() throws IOException {
        synchronized (ioLock) {
            try (ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                copyTo(previousFile, output);
                copyTo(file, output);
                return output.toByteArray();
            }
        }
    }

    void restoreRecentEvents() throws IOException {
        ArrayDeque<String> recovered = new ArrayDeque<>();
        synchronized (ioLock) {
            readRecentEvents(previousFile, recovered);
            readRecentEvents(file, recovered);
        }
        synchronized (memoryLock) {
            ArrayDeque<String> pending = new ArrayDeque<>(recentEvents);
            recentEvents.clear();
            for (String line : recovered) rememberLine(line);
            for (String line : pending) rememberLine(line);
        }
    }

    private String remember(String body, boolean includeInRecent) {
        String line = Instant.now().toString() + " " + body + "\n";
        if (includeInRecent) {
            synchronized (memoryLock) {
                rememberLine(line);
            }
        }
        return line;
    }

    private void rememberLine(String line) {
        if (line.contains(" REQUEST ") && !line.contains(" outcome=ok ")) lastFailure = line;
        if (line.contains(" UPLOAD ")) lastUpload = line;
        recentEvents.addLast(line);
        while (recentEvents.size() > MAX_RECENT_EVENTS) recentEvents.removeFirst();
    }

    private static void readRecentEvents(File source, ArrayDeque<String> recovered) throws IOException {
        if (!source.isFile()) return;
        try (BufferedReader reader = new BufferedReader(
            new InputStreamReader(new FileInputStream(source), StandardCharsets.UTF_8)
        )) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.length() > 512) continue;
                String safe = recoverableRecord(line);
                if (safe == null) continue;
                recovered.addLast(safe);
                while (recovered.size() > MAX_RECENT_EVENTS) recovered.removeFirst();
            }
        }
    }

    private static String recoverableRecord(String line) {
        int separator = line.indexOf(' ');
        if (separator <= 0) return null;
        String timestamp = line.substring(0, separator);
        try {
            Instant.parse(timestamp);
        } catch (Exception invalidTimestamp) {
            return null;
        }
        String body = line.substring(separator + 1);
        if (!isSafeContextRecord(body)) return null;
        return timestamp + " " + body + "\n";
    }

    private static boolean isSafeContextRecord(String body) {
        if (body.startsWith("EVENT ")) {
            String event = body.substring("EVENT ".length());
            if (EVENTS.contains(event)) return true;
            if (!event.startsWith("activity.")) return false;
            String[] parts = event.substring("activity.".length()).split("\\.", 2);
            return parts.length == 2
                && Arrays.asList("created", "started", "resumed", "paused", "stopped", "destroyed").contains(parts[0])
                && ACTIVITIES.contains(parts[1]);
        }
        if (body.startsWith("STATE ")) {
            String state = body.substring("STATE ".length());
            int separator = state.indexOf('=');
            return separator > 0 && state.indexOf('=', separator + 1) < 0
                && validState(state.substring(0, separator), state.substring(separator + 1));
        }
        if (body.startsWith("REQUEST ")) return isSafeRequestRecord(body);
        if (body.startsWith("UPLOAD ")) return UPLOAD.matcher(body).matches();
        if (!body.startsWith("PHASE ")) return false;
        String phaseAndDuration = body.substring("PHASE ".length());
        int separator = phaseAndDuration.indexOf(" duration_ms=");
        if (separator <= 0) return false;
        String phase = phaseAndDuration.substring(0, separator);
        if (!PHASES.contains(phase) || phase.startsWith("render.")) return false;
        return isDigits(phaseAndDuration.substring(separator + " duration_ms=".length()));
    }

    private static boolean isSafeRequestRecord(String body) {
        if (!body.startsWith("REQUEST ")) return false;
        String[] fields = body.substring("REQUEST ".length()).split(" ");
        if (fields.length != 6) return false;
        String method = null, path = null, stage = null, outcome = null;
        int status = Integer.MIN_VALUE;
        String duration = null;
        for (String field : fields) {
            int separator = field.indexOf('=');
            if (separator <= 0 || separator == field.length() - 1) return false;
            String key = field.substring(0, separator);
            String value = field.substring(separator + 1);
            switch (key) {
                case "method": method = value; break;
                case "path": path = value; break;
                case "stage": stage = value; break;
                case "status":
                    try { status = Integer.parseInt(value); }
                    catch (NumberFormatException invalidStatus) { return false; }
                    break;
                case "outcome": outcome = value; break;
                case "duration_ms": duration = value; break;
                default: return false;
            }
        }
        return REQUEST_METHODS.contains(method)
            && REQUEST_PATHS.contains(path)
            && REQUEST_STAGES.contains(stage)
            && status >= -1 && status <= 999
            && validOutcome(outcome, status)
            && isDigits(duration);
    }

    private static boolean isDigits(String value) {
        if (value == null || value.isEmpty()) return false;
        for (int i = 0; i < value.length(); i++) {
            if (!Character.isDigit(value.charAt(i))) return false;
        }
        return true;
    }

    private static boolean validState(String domain, String state) {
        if (state == null) return false;
        switch (domain == null ? "" : domain) {
            case "network":
                return Arrays.asList("lan", "natpierce", "easytier").contains(state);
            case "tunnel":
                return Arrays.asList("direct", "external", "paused", "releasing", "starting", "ready",
                    "waiting_demand", "waiting_network_or_vpn", "cooldown", "waiting_permission_or_config",
                    "retrying", "restricted").contains(state);
            case "sync":
                return Arrays.asList(
                    "waiting_catalog", "waiting_chat", "locating_chat", "subscribing",
                    "waiting_snapshot", "syncing_history", "waiting_live", "retrying", "bridge_retry",
                    "disconnected", "ready", "offline", "failed"
                ).contains(state);
            case "task":
                return Arrays.asList(
                    "unknown", "unconfirmed", "idle", "pending", "running",
                    "waiting_approval", "waiting_reply", "completed", "failed", "stopped"
                ).contains(state);
            case "chat_create":
                return Arrays.asList("started", "confirmed", "selected", "failed").contains(state);
            default:
                return false;
        }
    }

    private void appendWithRecent(String body, List<String> recent) throws IOException {
        String prefix = Instant.now().toString() + " ";
        StringBuilder entry = new StringBuilder(body);
        if (recent != null && !recent.isEmpty()) {
            String recentHeader = "RECENT_EVENTS\n";
            int available = segmentBytes
                - utf8Length(prefix)
                - utf8Length(body)
                - utf8Length(recentHeader);
            int first = recent.size();
            int contextBytes = 0;
            while (first > 0 && contextBytes < available) {
                String line = recent.get(first - 1);
                int lineBytes = utf8Length(line);
                if (line == null || contextBytes + lineBytes > available) break;
                contextBytes += lineBytes;
                first--;
            }
            if (first < recent.size()) {
                entry.append(recentHeader);
                for (int i = first; i < recent.size(); i++) entry.append(recent.get(i));
            }
            synchronized (ioLock) {
                appendLine(prefix + entry);
            }
            return;
        }
        synchronized (ioLock) {
            appendLine(prefix + entry);
        }
    }

    private void appendLine(String line) throws IOException {
        byte[] incoming = line.getBytes(StandardCharsets.UTF_8);
        if (incoming.length > segmentBytes) {
            int length = segmentBytes;
            while (length > 0 && length < incoming.length && (incoming[length] & 0xC0) == 0x80) length--;
            incoming = Arrays.copyOf(incoming, length);
        }

        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("Unable to create diagnostic log directory");
        }
        if (file.isFile() && file.length() + incoming.length > segmentBytes) rotate();
        try (FileOutputStream output = new FileOutputStream(file, true)) {
            output.write(incoming);
        }
    }

    private static int utf8Length(String value) {
        return value == null ? 0 : value.getBytes(StandardCharsets.UTF_8).length;
    }

    private void rotate() throws IOException {
        if (previousFile.exists() && !previousFile.delete()) {
            throw new IOException("Unable to rotate diagnostic log");
        }
        if (file.exists() && !file.renameTo(previousFile)) {
            try (FileInputStream input = new FileInputStream(file);
                 FileOutputStream output = new FileOutputStream(previousFile, false)) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
            }
            try (FileOutputStream ignored = new FileOutputStream(file, false)) {
            }
        }
    }

    private static void copyTo(File source, OutputStream output) throws IOException {
        if (!source.isFile()) return;
        try (FileInputStream input = new FileInputStream(source)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
        }
    }
}
