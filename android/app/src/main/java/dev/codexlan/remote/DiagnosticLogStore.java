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
        "main_thread.recovered",
        "chat.selected",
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
        "sync.await_desktop_ready",
        "sync.select_chat",
        "sync.state_poll",
        "sync.catalog_fetch",
        "sync.history_fetch",
        "render.build_rows",
        "render.apply_rows"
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

    synchronized void appendEvent(String event) throws IOException {
        appendRecord(noteEvent(event));
    }

    synchronized void appendActivityEvent(String phase, String activityName) throws IOException {
        appendRecord(noteActivityEvent(phase, activityName));
    }

    synchronized String noteEvent(String event) {
        if (!EVENTS.contains(event)) return null;
        return remember("EVENT " + event);
    }

    synchronized String noteActivityEvent(String phase, String activityName) {
        if (!ACTIVITIES.contains(activityName)) activityName = "OtherActivity";
        if (!Arrays.asList("created", "started", "resumed", "paused", "stopped", "destroyed").contains(phase)) return null;
        return remember("EVENT activity." + phase + "." + activityName);
    }

    synchronized String noteState(String domain, String state) {
        if (!validState(domain, state)) return null;
        return remember("STATE " + domain + "=" + state);
    }

    synchronized String notePhase(String phase, long durationMillis) {
        if (!PHASES.contains(phase)) return null;
        return remember("PHASE " + phase + " duration_ms=" + Math.max(0, durationMillis));
    }

    synchronized List<String> recentEvents() {
        return new ArrayList<>(recentEvents);
    }

    synchronized void appendRecord(String record) throws IOException {
        if (record != null) appendLine(record);
    }

    synchronized void appendCrash(Throwable error) throws IOException {
        appendCrash(error, recentEvents());
    }

    synchronized void appendCrash(Throwable error, List<String> recent) throws IOException {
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

    synchronized void appendMainThreadStall(long durationMillis, StackTraceElement[] frames) throws IOException {
        appendMainThreadStall(durationMillis, frames, recentEvents());
    }

    synchronized void appendMainThreadStall(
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

    synchronized boolean appendSystemAnrTrace(InputStream trace, long timestampMillis) throws IOException {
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
                if (line.matches("^\\s+at [A-Za-z0-9_.$<>]+\\([^\\r\\n]{0,160}\\)$")) {
                    entry.append(line.trim()).append('\n');
                    if (++frames >= MAX_STACK_FRAMES) break;
                }
            }
        }
        if (frames == 0) return false;
        appendWithRecent(entry.toString(), recentEvents());
        return true;
    }

    synchronized void writeTo(OutputStream output) throws IOException {
        copyTo(previousFile, output);
        copyTo(file, output);
    }

    synchronized byte[] readAll() throws IOException {
        try (ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            copyTo(previousFile, output);
            copyTo(file, output);
            return output.toByteArray();
        }
    }

    private String remember(String body) {
        String line = Instant.now().toString() + " " + body + "\n";
        recentEvents.addLast(line);
        while (recentEvents.size() > MAX_RECENT_EVENTS) recentEvents.removeFirst();
        return line;
    }

    private static boolean validState(String domain, String state) {
        if (state == null) return false;
        switch (domain == null ? "" : domain) {
            case "sync":
                return Arrays.asList(
                    "waiting_catalog", "waiting_chat", "locating_chat", "subscribing",
                    "waiting_snapshot", "syncing_history", "waiting_live", "retrying",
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
            appendLine(prefix + entry);
            return;
        }
        appendLine(prefix + entry);
    }

    private void append(String body) throws IOException {
        appendLine(Instant.now().toString() + " " + body);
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
