package dev.codexlan.remote;

import java.io.ByteArrayOutputStream;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import org.junit.Test;
import static org.junit.Assert.*;

public class DiagnosticLogStoreTest {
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

    @Test public void recentEventRingIsBoundedAndRejectsUnrecognizedStateOrPhase() throws Exception {
        File log = File.createTempFile("codex-diagnostics", ".log");
        log.delete();
        DiagnosticLogStore store = new DiagnosticLogStore(log, 2048);
        for (int i = 0; i < DiagnosticLogStore.MAX_RECENT_EVENTS + 11; i++) {
            store.appendRecord(store.notePhase("render.build_rows", i));
        }

        java.util.List<String> recent = store.recentEvents();
        assertEquals(DiagnosticLogStore.MAX_RECENT_EVENTS, recent.size());
        assertTrue(recent.get(0).contains("duration_ms=11"));
        assertTrue(recent.get(recent.size() - 1).contains("duration_ms=74"));
        assertNull(store.noteEvent("private token-value"));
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
}
