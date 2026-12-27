package dev.codexlan.remote;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.app.Application;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

final class Diagnostics {
    interface ExportCallback {
        void onComplete(boolean success);
    }

    private static final long HEARTBEAT_INTERVAL_MS = 500;
    private static final long[] STALL_SAMPLES_MS = {3000, 6000, 12000};
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final java.util.concurrent.ExecutorService WRITER = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "codex-diagnostics-writer");
        thread.setDaemon(true);
        return thread;
    });
    private static final Object STATE_LOCK = new Object();
    private static final Map<String, String> LAST_STATES = new HashMap<>();
    private static final DiagnosticPhaseSampler PHASE_SAMPLER = new DiagnosticPhaseSampler();
    private static final ConnectionQuality QUALITY = new ConnectionQuality(android.os.SystemClock::elapsedRealtime);
    private static final AtomicLong writeFailures = new AtomicLong();
    private static volatile DiagnosticLogStore store;
    private static boolean installed;

    private Diagnostics() {}

    static synchronized void install(Application application) {
        if (installed) return;
        installed = true;
        store = new DiagnosticLogStore(new java.io.File(application.getFilesDir(), "diagnostics/codex-lan.log"));
        DiagnosticLogStore startupStore = store;
        enqueue(() -> startupStore.restoreRecentEvents());
        recordEvent("diagnostics.started");

        application.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override public void onActivityCreated(Activity activity, android.os.Bundle state) {
                recordActivity("created", activity);
            }
            @Override public void onActivityStarted(Activity activity) {
                recordActivity("started", activity);
            }
            @Override public void onActivityResumed(Activity activity) {
                recordActivity("resumed", activity);
            }
            @Override public void onActivityPaused(Activity activity) {
                recordActivity("paused", activity);
            }
            @Override public void onActivityStopped(Activity activity) {
                recordActivity("stopped", activity);
            }
            @Override public void onActivitySaveInstanceState(Activity activity, android.os.Bundle state) {}
            @Override public void onActivityDestroyed(Activity activity) {
                recordActivity("destroyed", activity);
            }
        });

        Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            try {
                DiagnosticLogStore current = store;
                if (current != null) current.appendCrash(error, current.recentEvents());
            } catch (Throwable ignored) {
            }
            if (previous != null) previous.uncaughtException(thread, error);
            else if (thread.getThreadGroup() != null) thread.getThreadGroup().uncaughtException(thread, error);
        });

        startMainThreadMonitor();
        recordPreviousSystemAnr(application);
    }

    static void recordEvent(String event) {
        if ("sync.stream_resume".equals(event)) recordReconnect();
        DiagnosticLogStore current = store;
        if (current != null) enqueueRecord(current.noteEvent(event));
    }

    static void recordState(String domain, String state) {
        DiagnosticLogStore current = store;
        if (current == null) return;
        String record;
        synchronized (STATE_LOCK) {
            if ("sync".equals(domain) || "network".equals(domain)) QUALITY.state(domain, state);
            if (state != null && state.equals(LAST_STATES.get(domain))) return;
            record = current.noteState(domain, state);
            if (record == null) return;
            LAST_STATES.put(domain, state);
        }
        enqueueRecord(record);
    }

    static void recordPhase(String phase, long durationMillis) {
        DiagnosticLogStore current = store;
        if (current != null && PHASE_SAMPLER.shouldRecord(phase, android.os.SystemClock.elapsedRealtime())) {
            enqueueRecord(current.notePhase(phase, durationMillis));
        }
    }

    static void recordRequest(String method, String path, String stage, int status, String outcome, long durationMillis) {
        DiagnosticLogStore current = store;
        if (current == null) return;
        String route = DiagnosticLogStore.safeRequestPath(path);
        if (route == null) return;
        // Observe fast successful operations too, without adding them to the disk log.
        if ("POST".equals(method)) QUALITY.request(method, route, stage, status, outcome, durationMillis);
        enqueueRecord(current.noteRequest(method, route, stage, status, outcome, durationMillis));
    }

    static void recordUpload(long total, long initialOffset, long elapsedNanos, int retries) {
        QUALITY.transfer(true, total, initialOffset, elapsedNanos, retries);
        DiagnosticLogStore current = store;
        if (current != null) enqueueRecord(current.noteUpload(total, initialOffset,
            TimeUnit.NANOSECONDS.toMillis(elapsedNanos), retries));
    }

    static void recordDownload(long total, long initialOffset, long elapsedNanos) {
        QUALITY.transfer(false, total, initialOffset, elapsedNanos, 0);
    }

    static void recordSyncHeartbeat() { QUALITY.heartbeat(); }

    static void recordSyncFrame(boolean streaming, String kind) { QUALITY.frame(streaming, kind); }

    static void recordSyncFailure(Exception error) {
        ConnectionQuality.Failure reason;
        if (error instanceof RemoteApi.ApiException http) reason = ConnectionQuality.Failure.http(http.status);
        else if (error instanceof MobileState.SnapshotRequired) reason = ConnectionQuality.Failure.SNAPSHOT;
        else if (error instanceof org.json.JSONException) reason = ConnectionQuality.Failure.FORMAT;
        else reason = ConnectionQuality.Failure.transport(error);
        QUALITY.failed(reason);
    }

    static void recordReconnect() { QUALITY.reconnect(); }

    static ConnectionQuality.Snapshot connectionQuality(boolean connected) { return QUALITY.snapshot(connected); }

    static void resetConnectionQuality() {
        synchronized (STATE_LOCK) {
            QUALITY.reset();
            LAST_STATES.remove("network");
            LAST_STATES.remove("tunnel");
            LAST_STATES.remove("sync");
        }
    }

    static String summary(Context context){
        String version="";
        try{version=context.getPackageManager().getPackageInfo(context.getPackageName(),0).versionName;}catch(Exception ignored){}
        String state;
        synchronized(STATE_LOCK){state=LAST_STATES.toString();}
        return "Codex LAN "+version+" · Android "+Build.VERSION.RELEASE+"\n"+
            state+"\n"+
            "Obsidian "+LiveSyncBridge.summary()+"\n"+(store==null?"":store.recentTransferSummary());
    }
    static void share(Activity activity,ChatFiles files){
        String header=summary(activity);
        WRITER.execute(()->{
            try{
                java.io.ByteArrayOutputStream bytes=new java.io.ByteArrayOutputStream();
                store.writeTo(bytes);
                java.io.File log=files.writeExport("codex-lan-diagnostics.txt",header+bytes.toString("UTF-8"));
                MAIN.post(()->{if(!activity.isDestroyed())files.shareFile(log,"分享诊断日志");});
            }catch(Exception error){
                MAIN.post(()->android.widget.Toast.makeText(activity,"无法生成日志",android.widget.Toast.LENGTH_SHORT).show());
            }
        });
    }
    static void export(Context context, Uri destination, ExportCallback callback) {
        Context appContext = context.getApplicationContext();
        DiagnosticLogStore current = store;
        WRITER.execute(() -> {
            boolean success = false;
            try (OutputStream output = appContext.getContentResolver().openOutputStream(destination, "wt")) {
                if (output == null || current == null) throw new java.io.IOException("No output stream");
                output.write(summary(appContext).getBytes(StandardCharsets.UTF_8));
                output.write(("DIAGNOSTICS_WRITE_FAILURES " + writeFailures.get() + "\n").getBytes(StandardCharsets.UTF_8));
                output.write(("ANDROID_API " + Build.VERSION.SDK_INT + " APP_VERSION_CODE "
                    + appContext.getPackageManager().getPackageInfo(appContext.getPackageName(), 0).getLongVersionCode()
                    + "\n").getBytes(StandardCharsets.UTF_8));
                current.writeTo(output);
                output.flush();
                success = true;
            } catch (Exception ignored) {
                writeFailures.incrementAndGet();
            }
            boolean result = success;
            MAIN.post(() -> callback.onComplete(result));
        });
    }

    private static void recordActivity(String phase, Activity activity) {
        DiagnosticLogStore current = store;
        if (current != null) enqueueRecord(current.noteActivityEvent(phase, activity.getClass().getSimpleName()));
    }

    private static void enqueueRecord(String record) {
        if (record != null) enqueue(() -> store.appendRecord(record));
    }

    private static void enqueue(IoAction action) {
        if (store == null) return;
        WRITER.execute(() -> {
            try {
                action.run();
            } catch (Exception ignored) {
                writeFailures.incrementAndGet();
            }
        });
    }

    private static void startMainThreadMonitor() {
        Handler mainHandler = new Handler(Looper.getMainLooper());
        AtomicLong lastHeartbeat = new AtomicLong(System.nanoTime());
        AtomicInteger samples = new AtomicInteger();
        Runnable heartbeat = new Runnable() {
            @Override public void run() {
                lastHeartbeat.set(System.nanoTime());
                if (samples.getAndSet(0) > 0) recordEvent("main_thread.recovered");
                mainHandler.postDelayed(this, HEARTBEAT_INTERVAL_MS);
            }
        };
        mainHandler.post(heartbeat);

        ScheduledExecutorService monitor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "codex-main-thread-watchdog");
            thread.setDaemon(true);
            return thread;
        });
        monitor.scheduleAtFixedRate(() -> {
            long beat = lastHeartbeat.get();
            long stalledMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - beat);
            int sample = samples.get();
            if (sample >= STALL_SAMPLES_MS.length || stalledMillis < STALL_SAMPLES_MS[sample]) return;
            try {
                StackTraceElement[] frames = Looper.getMainLooper().getThread().getStackTrace();
                if (beat != lastHeartbeat.get() || !samples.compareAndSet(sample, sample + 1)) return;
                DiagnosticLogStore current = store;
                if (current != null) {
                    current.appendMainThreadStall(stalledMillis, frames, current.recentEvents());
                }
            } catch (Throwable ignored) {
                writeFailures.incrementAndGet();
            }
        }, 1, 1, TimeUnit.SECONDS);
    }

    private static void recordPreviousSystemAnr(Application application) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return;
        WRITER.execute(() -> {
            try {
                Api30.recordPreviousSystemAnr(application);
            } catch (Exception ignored) {
            }
        });
    }

    @android.annotation.TargetApi(30)
    private static final class Api30 {
        static void recordPreviousSystemAnr(Application application) throws Exception {
            android.content.SharedPreferences preferences =
                application.getSharedPreferences("diagnostics", Context.MODE_PRIVATE);
            long lastTimestamp = preferences.getLong("lastSystemAnrTimestamp", 0);
            ActivityManager manager = application.getSystemService(ActivityManager.class);
            if (manager == null) return;
            for (ApplicationExitInfo exit : manager.getHistoricalProcessExitReasons(
                application.getPackageName(), 0, 8
            )) {
                long timestamp = exit.getTimestamp();
                if (exit.getReason() != ApplicationExitInfo.REASON_ANR || timestamp <= lastTimestamp) continue;
                if (!application.getPackageName().equals(exit.getProcessName())) continue;
                boolean captured = false;
                try (java.io.InputStream trace = exit.getTraceInputStream()) {
                    captured = store.appendSystemAnrTrace(trace, timestamp);
                } catch (java.io.IOException | RuntimeException unavailable) {
                    // Some devices report the exit but withhold the trace.
                }
                if (!captured) store.appendSystemAnrWithoutTrace(timestamp);
                preferences.edit().putLong("lastSystemAnrTimestamp", timestamp).commit();
                break;
            }
        }
    }

    private interface IoAction {
        void run() throws Exception;
    }
}
