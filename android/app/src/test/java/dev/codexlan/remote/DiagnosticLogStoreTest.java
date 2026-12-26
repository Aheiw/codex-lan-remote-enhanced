package dev.codexlan.remote;

import java.io.ByteArrayOutputStream;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import static org.junit.Assert.*;

public class DiagnosticLogStoreTest {
    @Test public void nestedExceptionsShareOneFrameLimitWithoutExposingMessages() throws Exception {
        File log = File.createTempFile("codex-diagnostics", ".log");
        try {
            DiagnosticLogStore store = new DiagnosticLogStore(log);
            Throwable inner = new Exception("sensitive cause");
            Throwable outer = new Exception("sensitive failure", inner);
            StackTraceElement[] frames = new StackTraceElement[60];
            java.util.Arrays.fill(frames, new StackTraceElement("Example", "read", null, -1));
            outer.setStackTrace(frames);
            inner.setStackTrace(frames);
            store.appendCrash(outer);
            String text = new String(store.readAll(), StandardCharsets.UTF_8);
            assertEquals(80, text.lines().filter(line -> line.contains("Example#read(Unknown Source)")).count());
            assertFalse(text.contains("sensitive"));
        } finally { log.delete(); }
    }

    @Test public void obsidianLogsOnlyPredefinedFailureCodes() throws Exception {
        File log=File.createTempFile("obsidian-diagnostics",".log");
        try{
            DiagnosticLogStore store=new DiagnosticLogStore(log);
            for(String event:new String[]{"obsidian.bridge_unavailable","obsidian.connect_failed","obsidian.tls_interrupted"}){
                assertNotNull(store.noteEvent(event));
                assertNull(store.noteEvent(event+" private data"));
            }
        }finally{log.delete();}
    }

    @Test public void exitWithoutTraceStillExportsPriorContextAfterRestart() throws Exception {
        File log = File.createTempFile("codex-diagnostics", ".log");
        DiagnosticLogStore first = new DiagnosticLogStore(log);
        first.appendEvent("chat.selected");
        first.appendMainThreadStall(3000, new StackTraceElement[0]);
        long exit = System.currentTimeMillis();
        DiagnosticLogStore second = new DiagnosticLogStore(log);
        second.restoreRecentEvents();
        assertFalse(second.appendSystemAnrTrace(null, exit));
        second.appendSystemAnrWithoutTrace(exit);
        String text = new String(second.readAll(), StandardCharsets.UTF_8);
        assertTrue(text.contains("MAIN_THREAD_STALL"));
        assertTrue(text.contains("SYSTEM_ANR_EXIT\nexit_timestamp_ms=" + exit));
        assertTrue(text.substring(text.indexOf("SYSTEM_ANR_EXIT")).contains("chat.selected"));
        assertFalse(text.contains("SYSTEM_ANR_TRACE"));
        log.delete();
    }

    @Test public void crashLogKeepsStackButNeverPersistsExceptionMessage() throws Exception {
        File log = File.createTempFile("codex-diagnostics", ".log");
        log.delete();
        DiagnosticLogStore store = new DiagnosticLogStore(log);
        store.appendCrash(new IllegalStateException("private chat body and pairing secret"));

        String contents = new String(store.readAll(), StandardCharsets.UTF_8);
        assertTrue(contents.contains("UNCAUGHT_EXCEPTION"));
        assertTrue(contents.contains("java.lang.IllegalStateException"));
        assertTrue(contents.contains("DiagnosticLogStoreTest"));
        assertFalse(contents.contains("private chat body"));
        assertFalse(contents.contains("pairing secret"));
        log.delete();
    }

    @Test public void logIsBoundedAndExportWritesThePersistedBytes() throws Exception {
        File log = File.createTempFile("codex-diagnostics", ".log");
        log.delete();
        DiagnosticLogStore store = new DiagnosticLogStore(log, 2048);
        for (int i = 0; i < 100; i++) {
            store.appendEvent("diagnostics.started");
            store.appendMainThreadStall(i, new StackTraceElement[]{
                new StackTraceElement("sample.Main", "blocked", "Main.java", i)
            });
        }

        byte[] contents = store.readAll();
        ByteArrayOutputStream exported = new ByteArrayOutputStream();
        store.writeTo(exported);
        assertTrue(contents.length <= 2048);
        assertArrayEquals(contents, exported.toByteArray());
        assertTrue(new String(contents, StandardCharsets.UTF_8).contains("MAIN_THREAD_STALL"));
        log.delete();
    }

    @Test public void eventAndActivityLabelsAreAllowlisted() throws Exception {
        File log = File.createTempFile("codex-diagnostics", ".log");
        log.delete();
        DiagnosticLogStore store = new DiagnosticLogStore(log);
        store.appendEvent("diagnostics.started");
        store.appendEvent("user-secret-token");
        store.appendActivityEvent("resumed", "MainActivity");
        store.appendActivityEvent("resumed", "token-value");

        String contents = new String(store.readAll(), StandardCharsets.UTF_8);
        assertTrue(contents.contains("EVENT diagnostics.started"));
        assertTrue(contents.contains("activity.resumed.MainActivity"));
        assertFalse(contents.contains("user-secret-token"));
        assertFalse(contents.contains("token-value"));
        log.delete();
    }

    @Test public void crashAndStallEntriesIncludeBoundedRecentSafeEvents() throws Exception {
        File log = File.createTempFile("codex-diagnostics", ".log");
        log.delete();
        DiagnosticLogStore store = new DiagnosticLogStore(log, 4096);
        store.appendEvent("diagnostics.started");
        store.appendRecord(store.noteState("sync", "waiting_catalog"));
        store.appendRecord(store.notePhase("sync.state_poll", 321));
        store.appendCrash(new IllegalStateException("private message body and bearer-token"));
        store.appendMainThreadStall(5001, new StackTraceElement[]{
            new StackTraceElement("sample.Main", "blocked", "Main.java", 24)
        });

        String contents = new String(store.readAll(), StandardCharsets.UTF_8);
        assertTrue(contents.contains("UNCAUGHT_EXCEPTION"));
        assertTrue(contents.contains("MAIN_THREAD_STALL"));
        assertTrue(contents.contains("RECENT_EVENTS"));
        assertTrue(contents.contains("STATE sync=waiting_catalog"));
        assertTrue(contents.contains("PHASE sync.state_poll duration_ms=321"));
        assertTrue(contents.contains("note=watchdog_sample_not_android_anr_trace"));
        assertFalse(contents.contains("private message body"));
        assertFalse(contents.contains("bearer-token"));
        log.delete();
        new File(log.getPath() + ".previous").delete();
    }

    @Test public void requestDiagnosticsKeepOnlySafeRouteAndStatus() throws Exception {
        File log = File.createTempFile("codex-diagnostics", ".log");
        log.delete();
        DiagnosticLogStore store = new DiagnosticLogStore(log);

        String request = store.noteRequest(
            "GET",
            "/v1/state?delta=1&after=private-thread-token",
            "parse",
            502,
            "http_502",
            137
        );
        assertNotNull(request);
        store.appendRecord(request);
        assertNull(store.noteRequest("GET", "/gw/codex/v1/responses?token=private", "response", 502, "http_502", 1));
        assertNull(store.noteRequest("PATCH", "/v1/state", "response", 502, "http_502", 1));

        String contents = new String(store.readAll(), StandardCharsets.UTF_8);
        assertTrue(contents.contains("REQUEST method=GET path=/v1/state stage=parse status=502 outcome=http_502 duration_ms=137"));
        assertFalse(contents.contains("private-thread-token"));
        assertFalse(contents.contains("private"));

        DiagnosticLogStore restarted = new DiagnosticLogStore(log);
        restarted.restoreRecentEvents();
        assertTrue(restarted.recentEvents().stream().anyMatch(
            line -> line.contains("REQUEST method=GET path=/v1/state stage=parse status=502 outcome=http_502")
        ));
        log.delete();
        new File(log.getPath() + ".previous").delete();
    }

    @Test public void uploadDiagnosticsKeepOnlyAggregateTransferFacts() throws Exception {
        File log = File.createTempFile("codex-diagnostics", ".log");
        log.delete();
        DiagnosticLogStore store = new DiagnosticLogStore(log);
        String record = store.noteUpload(4_000_000, 1_000_000, 2_000, 2);
        assertNotNull(record);
        store.appendRecord(record);
        String contents = new String(store.readAll(), StandardCharsets.UTF_8);
        assertTrue(contents.contains("UPLOAD bytes=3000000 duration_ms=2000 bytes_per_second=1500000 retries=2 resumed=true"));
        assertFalse(contents.contains("private"));
        assertNull(store.noteUpload(1, 1, 1, 0));
        assertNull(store.noteUpload(4_000_000, -1, 2_000, 0));
        log.delete();
        new File(log.getPath() + ".previous").delete();
    }

    @Test public void vpnRecoveryEventsAreAllowlisted() throws Exception {
        DiagnosticLogStore store = new DiagnosticLogStore(File.createTempFile("codex-diagnostics", ".log"));
        assertNotNull(store.noteEvent("sync.vpn_restore"));
        assertNotNull(store.noteEvent("obsidian.vpn_restore"));
        assertNotNull(store.noteEvent("easytier.vpn_revoked"));
        assertNotNull(store.noteEvent("natpierce.vpn_revoked"));
        assertNull(store.noteEvent("sync.vpn_restore private"));
    }

    @Test public void recentEventRingIsBoundedAndRejectsUnrecognizedStateOrPhase() throws Exception {
        File log = File.createTempFile("codex-diagnostics", ".log");
        log.delete();
        DiagnosticLogStore store = new DiagnosticLogStore(log, 2048);
        for (int i = 0; i < DiagnosticLogStore.MAX_RECENT_EVENTS + 11; i++) {
            store.appendRecord(store.notePhase("sync.state_poll", i));
        }

        java.util.List<String> recent = store.recentEvents();
        assertEquals(DiagnosticLogStore.MAX_RECENT_EVENTS, recent.size());
        assertTrue(recent.get(0).contains("duration_ms=11"));
        assertTrue(recent.get(recent.size() - 1).contains("duration_ms=74"));
        assertNull(store.noteEvent("private token-value"));
        assertTrue(store.noteEvent("natpierce_punch_failed").contains("natpierce_punch_failed"));
        assertNull(store.noteEvent("natpierce_punch_failed private-value"));
        assertNull(store.noteState("sync", "waiting_catalog private-token"));
        assertNull(store.notePhase("private-token", 42));
        assertTrue(store.readAll().length <= 2048);
        log.delete();
        new File(log.getPath() + ".previous").delete();
    }

    @Test public void systemAnrTracePersistsOnlyMainThreadFrames() throws Exception {
        File log = File.createTempFile("codex-diagnostics", ".log");
        log.delete();
        DiagnosticLogStore store = new DiagnosticLogStore(log);
        store.appendEvent("diagnostics.started");
        String trace = "Cmd line: dev.codexlan.remote token-secret\n"
            + "\"main\" prio=5 tid=1 Runnable\n"
            + "   at dev.codexlan.remote.MainActivity.render(MainActivity.java:18)\n"
            + "   at android.os.Looper.loop(Looper.java:222)\n"
            + "\"private-message-token\" prio=5 tid=99 Waiting\n"
            + "   at sample.Other.wait(Other.java:9)\n";
        assertTrue(store.appendSystemAnrTrace(
            new ByteArrayInputStream(trace.getBytes(StandardCharsets.UTF_8)),
            1234
        ));

        String contents = new String(store.readAll(), StandardCharsets.UTF_8);
        assertTrue(contents.contains("SYSTEM_ANR_TRACE"));
        assertTrue(contents.contains("exit_timestamp_ms=1234"));
        assertTrue(contents.contains("MainActivity.java:18"));
        assertTrue(contents.contains("Looper.java:222"));
        assertFalse(contents.contains("token-secret"));
        assertFalse(contents.contains("private-message-token"));
        assertFalse(contents.contains("Other.java:9"));
        log.delete();
        new File(log.getPath() + ".previous").delete();
    }

    @Test public void restoredContextSurvivesRotationAndIsAttachedToPreviousProcessAnr() throws Exception {
        File log = File.createTempFile("codex-diagnostics", ".log");
        log.delete();
        DiagnosticLogStore firstProcess = new DiagnosticLogStore(log, 4096);
        firstProcess.appendEvent("diagnostics.started");
        firstProcess.appendRecord(firstProcess.noteState("sync", "waiting_catalog"));
        for (int i = 0; i < 30; i++) {
            firstProcess.appendRecord(firstProcess.notePhase("sync.state_poll", i));
        }
        firstProcess.appendRecord(firstProcess.noteState("sync", "waiting_chat"));
        for (int i = 0; i < 20; i++) {
            firstProcess.appendRecord(firstProcess.notePhase("sync.state_poll", i + 30));
        }
        firstProcess.appendRecord(firstProcess.noteState("sync", "ready"));

        DiagnosticLogStore restartedProcess = new DiagnosticLogStore(log, 4096);
        restartedProcess.restoreRecentEvents();
        java.util.List<String> recovered = restartedProcess.recentEvents();
        assertTrue(recovered.stream().anyMatch(line -> line.contains("STATE sync=waiting_chat")));
        assertTrue(recovered.stream().anyMatch(line -> line.contains("STATE sync=ready")));
        assertTrue(recovered.size() <= DiagnosticLogStore.MAX_RECENT_EVENTS);
        File previousFile = new File(log.getPath() + ".previous");
        assertTrue(previousFile.isFile());
        String previous = new String(
            java.nio.file.Files.readAllBytes(previousFile.toPath()),
            StandardCharsets.UTF_8
        );
        String current = new String(java.nio.file.Files.readAllBytes(log.toPath()), StandardCharsets.UTF_8);
        String previousOnlyRecord = java.util.Arrays.stream(previous.split("\\R"))
            .filter(line -> line.contains("PHASE sync.state_poll duration_ms="))
            .filter(line -> !current.contains(line))
            .findFirst()
            .orElse(null);
        assertNotNull(previousOnlyRecord);
        assertTrue(recovered.stream().anyMatch(line -> line.trim().equals(previousOnlyRecord)));

        String trace = "\"main\" prio=5 tid=1 Runnable\n"
            + "   at dev.codexlan.remote.MainActivity.render(MainActivity.java:18)\n"
            + "\"worker\" prio=5 tid=2 Waiting\n"
            + "   at sample.Other.wait(Other.java:9)\n";
        assertTrue(restartedProcess.appendSystemAnrTrace(
            new ByteArrayInputStream(trace.getBytes(StandardCharsets.UTF_8)),
            System.currentTimeMillis() + 10_000
        ));
        String contents = new String(restartedProcess.readAll(), StandardCharsets.UTF_8);
        String anr = contents.substring(contents.lastIndexOf("SYSTEM_ANR_TRACE"));
        assertTrue(anr.contains("RECENT_EVENTS"));
        assertTrue(anr.contains("STATE sync=waiting_chat"));
        assertTrue(anr.contains("STATE sync=ready"));
        assertFalse(anr.contains("Other.java:9"));
        log.delete();
        previousFile.delete();
    }

    @Test public void systemAnrContextExcludesEventsAfterExitTimestamp() throws Exception {
        File log = File.createTempFile("codex-diagnostics", ".log");
        log.delete();
        DiagnosticLogStore store = new DiagnosticLogStore(log);
        store.appendRecord(store.noteState("sync", "waiting_chat"));
        long exitTimestampMillis = System.currentTimeMillis();
        while (System.currentTimeMillis() <= exitTimestampMillis) Thread.sleep(1);
        store.appendRecord(store.noteState("sync", "ready"));

        String trace = "\"main\" prio=5 tid=1 Runnable\n"
            + "   at dev.codexlan.remote.MainActivity.render(MainActivity.java:18)\n";
        assertTrue(store.appendSystemAnrTrace(
            new ByteArrayInputStream(trace.getBytes(StandardCharsets.UTF_8)),
            exitTimestampMillis
        ));

        String contents = new String(store.readAll(), StandardCharsets.UTF_8);
        String anr = contents.substring(contents.lastIndexOf("SYSTEM_ANR_TRACE"));
        assertTrue(anr.contains("STATE sync=waiting_chat"));
        assertFalse(anr.contains("STATE sync=ready"));
        log.delete();
        new File(log.getPath() + ".previous").delete();
    }

    @Test public void renderTimingFloodDoesNotEvictImportantRecentContext() throws Exception {
        File log = File.createTempFile("codex-diagnostics", ".log");
        log.delete();
        DiagnosticLogStore store = new DiagnosticLogStore(log, 4096);
        store.appendRecord(store.noteState("sync", "waiting_catalog"));
        store.appendRecord(store.noteActivityEvent("resumed", "MainActivity"));
        for (int i = 0; i < 100; i++) {
            store.appendRecord(store.notePhase("render.apply_rows", i));
        }

        java.util.List<String> recent = store.recentEvents();
        assertTrue(recent.stream().anyMatch(line -> line.contains("STATE sync=waiting_catalog")));
        assertTrue(recent.stream().anyMatch(line -> line.contains("activity.resumed.MainActivity")));
        assertFalse(recent.stream().anyMatch(line -> line.contains("render.apply_rows")));
        log.delete();
        new File(log.getPath() + ".previous").delete();
    }

    @Test public void fileAppendDoesNotWaitForSlowExportOutput() throws Exception {
        File log = File.createTempFile("codex-diagnostics", ".log");
        log.delete();
        DiagnosticLogStore store = new DiagnosticLogStore(log);
        store.appendEvent("diagnostics.started");

        CountDownLatch outputBlocked = new CountDownLatch(1);
        CountDownLatch releaseOutput = new CountDownLatch(1);
        CountDownLatch noteFinished = new CountDownLatch(1);
        AtomicReference<Throwable> writerFailure = new AtomicReference<>();
        AtomicReference<Throwable> noteFailure = new AtomicReference<>();
        Thread exporter = new Thread(() -> {
            try {
                store.writeTo(new OutputStream() {
                    private void blockOnce() throws java.io.IOException {
                        if (outputBlocked.getCount() == 0) return;
                        outputBlocked.countDown();
                        try {
                            if (!releaseOutput.await(2, TimeUnit.SECONDS)) {
                                throw new java.io.IOException("test output timed out");
                            }
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new java.io.IOException(interrupted);
                        }
                    }

                    @Override public void write(int value) throws java.io.IOException {
                        blockOnce();
                    }

                    @Override public void write(byte[] bytes, int offset, int length) throws java.io.IOException {
                        blockOnce();
                    }
                });
            } catch (Throwable failure) {
                writerFailure.set(failure);
            }
        }, "diagnostic-export-test");
        Thread recorder = new Thread(() -> {
            try {
                store.appendEvent("main_thread.recovered");
            } catch (Throwable failure) {
                noteFailure.set(failure);
            } finally {
                noteFinished.countDown();
            }
        }, "diagnostic-note-test");
        boolean noteFinishedWhileOutputBlocked;
        try {
            exporter.start();
            assertTrue(outputBlocked.await(2, TimeUnit.SECONDS));
            recorder.start();
            noteFinishedWhileOutputBlocked = noteFinished.await(300, TimeUnit.MILLISECONDS);
        } finally {
            releaseOutput.countDown();
            exporter.join(2000);
            recorder.join(2000);
        }
        assertTrue(noteFinishedWhileOutputBlocked);
        assertFalse(exporter.isAlive());
        assertFalse(recorder.isAlive());
        assertNull(writerFailure.get());
        assertNull(noteFailure.get());
        assertTrue(new String(store.readAll(), StandardCharsets.UTF_8)
            .contains("main_thread.recovered"));
        log.delete();
        new File(log.getPath() + ".previous").delete();
    }
}
