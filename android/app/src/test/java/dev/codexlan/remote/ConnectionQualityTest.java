package dev.codexlan.remote;

import dev.codexlan.remote.ConnectionQuality.Failure;
import java.io.IOException;
import java.net.SocketTimeoutException;
import javax.net.ssl.SSLException;
import org.junit.Test;
import static org.junit.Assert.*;

public class ConnectionQualityTest {
    private long now = 10_000;
    private final ConnectionQuality quality = new ConnectionQuality(() -> now);

    @Test public void noObservationsMeansUnknownNotHealthyOrZero() {
        ConnectionQuality.Snapshot empty = quality.snapshot(false);
        for (String value : new String[] {empty.mode(), empty.sync(), empty.signal(), empty.frame(),
                empty.rtt(), empty.command(), empty.select(), empty.create(), empty.upload(),
                empty.download(), empty.reconnect(), empty.failure()}) assertEquals("未知", value);
    }

    @Test public void successfulInteractiveRequestsAreSeparateFromRttPollingAndFailures() {
        quality.request("POST", "/v1/command", "complete", 200, "ok", 72);
        quality.request("POST", "/v1/select", "complete", 200, "ok", 0);
        quality.request("POST", "/v1/threads/new", "complete", 200, "ok", 1250);
        now += 2000;
        quality.request("GET", "/v1/state", "complete", 200, "ok", 20000);
        quality.request("GET", "/v1/info", "complete", 200, "ok", 9);
        quality.request("GET", "/v1/command/receipt", "complete", 200, "ok", 8);
        quality.request("POST", "/v1/command", "parse", 200, "invalid_json", 890);
        quality.request("POST", "/v1/command", "complete", 429, "http_429", 201);
        quality.request("POST", "/v1/command", "complete", 200, "ok", -1);
        quality.request("GET", "/v1/command", "complete", 200, "ok", 7);
        ConnectionQuality.Snapshot result = quality.snapshot(true);
        assertEquals("72 ms · 2 秒前", result.command());
        assertEquals("<1 ms · 2 秒前", result.select());
        assertEquals("1250 ms · 2 秒前", result.create());
        assertEquals("未知", result.rtt());
        assertEquals("未知", result.reconnect());
    }

    @Test public void goodputCountsOnlyNewBytesAndKeepsDirectionsIndependent() {
        quality.transfer(true, 3 * 1024 * 1024, 1024 * 1024, 2_000_000_000L, 2);
        quality.transfer(false, 4096, 3072, 500_000_000L, 0);
        assertEquals("1.00 MiB/s · 续传 · 重试 2 次 · 刚刚", quality.snapshot(true).upload());
        assertEquals("2.0 KiB/s · 续传 · 刚刚", quality.snapshot(true).download());
        now += 60000;
        quality.transfer(false, 4096, 0, 1_000_000_000L, 0);
        assertEquals("4.0 KiB/s · 刚刚", quality.snapshot(true).download());
        assertTrue(quality.snapshot(true).upload().endsWith("1 分钟前"));
        quality.transfer(false, 1, 0, 4_000_000_000L, 0);
        assertEquals("<1 B/s · 刚刚", quality.snapshot(true).download());
    }

    @Test public void transferRatesRoundHalfUpAfterChoosingTheUnit() {
        quality.transfer(true, 21 * 1024, 0, 20_000_000_000L, 0);
        quality.transfer(false, 201 * 1024 * 1024, 0, 200_000_000_000L, 0);
        assertEquals("1.1 KiB/s · 刚刚", quality.snapshot(true).upload());
        assertEquals("1.01 MiB/s · 刚刚", quality.snapshot(true).download());

        quality.transfer(true, 1023, 0, 1_000_000_000L, 0);
        quality.transfer(false, 1024 * 1024 - 1, 0, 1_000_000_000L, 0);
        assertEquals("1023 B/s · 刚刚", quality.snapshot(true).upload());
        assertEquals("1024.0 KiB/s · 刚刚", quality.snapshot(true).download());
    }

    @Test public void invalidMeasurementsCannotCreateOrReplaceACompletedTransfer() {
        quality.transfer(false, 10, -1, 1, 0);
        quality.transfer(false, 10, 10, 1, 0);
        quality.transfer(false, 0, 0, 1, 0);
        quality.transfer(false, 10, 0, 0, 0);
        quality.transfer(true, 42, 0, 1_000_000_000L, 0);
        quality.transfer(true, 10, 11, 1, 0);
        quality.transfer(true, 10, 0, 1, -1);
        assertEquals("未知", quality.snapshot(true).download());
        assertEquals("42 B/s · 刚刚", quality.snapshot(true).upload());
    }

    @Test public void heartbeatsAndHistoryAreNotProofOfLiveDesktopSync() {
        quality.heartbeat();
        assertEquals("未知", quality.snapshot(true).sync());
        assertEquals("未知", quality.snapshot(true).frame());
        quality.frame(true, "full");
        quality.state("sync", "waiting_live");
        now += 10000;
        quality.heartbeat();
        assertEquals("流式心跳 · 刚刚", quality.snapshot(false).signal());
        assertEquals("完整快照 · 10 秒前", quality.snapshot(false).frame());
        assertEquals("等待桌面实时状态", quality.snapshot(false).sync());
        quality.state("sync", "ready_history_pending");
        assertEquals("实时已就绪，历史待补齐", quality.snapshot(true).sync());
        assertEquals("未知", quality.snapshot(false).sync());
        quality.frame(false, "delta");
        quality.state("sync", "ready");
        assertEquals("轮询响应 · 刚刚", quality.snapshot(true).signal());
        assertEquals("增量更新 · 刚刚", quality.snapshot(true).frame());
        assertEquals("实时已就绪", quality.snapshot(true).sync());
        now += 61000;
        assertEquals("未知", quality.snapshot(true).sync());
        assertTrue(quality.snapshot(true).frame().endsWith("1 分钟前"));
    }

    @Test public void uninterruptedHeartbeatsMaintainButNeverResurrectReadiness() {
        quality.state("sync", "ready");
        for (int i = 0; i < 8; i++) {
            now += 10000;
            quality.heartbeat();
        }
        assertEquals("实时已就绪", quality.snapshot(true).sync());
        assertEquals("未知", quality.snapshot(false).sync());
        now += 61000;
        quality.heartbeat();
        assertEquals("流式心跳 · 刚刚", quality.snapshot(true).signal());
        assertEquals("未知", quality.snapshot(true).sync());
    }

    @Test public void onlyAConfirmedRetryConsumesThePendingFailure() {
        quality.state("sync", "ready");
        quality.failed(Failure.TIMEOUT);
        assertEquals("未知", quality.snapshot(true).sync());
        assertEquals("未知", quality.snapshot(true).reconnect());
        quality.reconnect();
        quality.frame(true, "delta");
        now += 5000;
        quality.failed(Failure.http(403));
        quality.state("sync", "failed");
        assertEquals("访问被拒绝 · 刚刚", quality.snapshot(false).failure());
        assertEquals("请求超时 · 5 秒前", quality.snapshot(false).reconnect());
        quality.frame(true, "full");
        quality.reconnect();
        assertEquals("请求超时 · 5 秒前", quality.snapshot(true).reconnect());
        quality.failed(Failure.OTHER);
        quality.reconnect();
        assertEquals("未知", quality.snapshot(false).reconnect());
    }

    @Test public void failureClassificationIsBoundedAndNeverReadsMessages() {
        IOException wrapper = new IOException() {
            @Override public String getMessage() { throw new AssertionError("message read"); }
            @Override public String toString() { throw new AssertionError("exception rendered"); }
        };
        wrapper.initCause(new SocketTimeoutException("private"));
        assertEquals(Failure.TIMEOUT, Failure.transport(wrapper));
        assertEquals(Failure.CERTIFICATE, Failure.transport(new SSLException(new java.security.cert.CertificateException())));
        assertEquals(Failure.INTERRUPTED, Failure.transport(new SSLException(new java.io.EOFException())));
        assertEquals(Failure.TLS, Failure.transport(new SSLException("private")));
        Exception cycle = new Exception();
        cycle.initCause(new Exception(cycle));
        assertEquals(Failure.OTHER, Failure.transport(cycle));
        assertEquals(Failure.LIMITED, Failure.http(429));
        assertEquals(Failure.SERVER, Failure.http(503));
        assertEquals(Failure.OTHER, Failure.http(200));
    }

    @Test public void changingRouteOrClearingPairingDropsOldSamplesAndLateTransfers() {
        quality.state("network", "lan");
        quality.state("sync", "ready");
        quality.frame(true, "full");
        quality.failed(Failure.DNS);
        quality.reconnect();
        quality.transfer(true, 1000, 0, 1_000_000_000L, 0);
        quality.state("network", "easytier");
        now += 100;
        quality.request("POST", "/v1/command", "complete", 200, "ok", 900);
        quality.transfer(true, 1000, 0, 1_000_000_000L, 0);
        assertEquals("EasyTier", quality.snapshot(false).mode());
        assertEquals("未知", quality.snapshot(false).command());
        assertEquals("未知", quality.snapshot(false).upload());
        assertEquals("未知", quality.snapshot(false).frame());
        assertEquals("未知", quality.snapshot(false).reconnect());
        quality.request("POST", "/v1/command", "complete", 200, "ok", 90);
        assertEquals("90 ms · 刚刚", quality.snapshot(true).command());
        quality.reset();
        assertEquals(new ConnectionQuality(() -> now).snapshot(false), quality.snapshot(false));
    }

    @Test public void unknownLabelsCannotReachTheSnapshotOrTheLog() {
        String privateText = "private-data";
        quality.state("network", privateText);
        quality.state("sync", "ready " + privateText);
        quality.frame(true, "full " + privateText);
        quality.failed(Failure.transport(new Exception(privateText)));
        quality.request("POST", "/v1/command/" + privateText, "complete", 200, "ok", 50);
        assertFalse(quality.snapshot(true).toString().contains(privateText));
        assertEquals("未知", quality.snapshot(true).mode());
        assertEquals("未知", quality.snapshot(true).frame());
        assertEquals("未知", quality.snapshot(true).command());
        DiagnosticLogStore store = new DiagnosticLogStore(new java.io.File("unused"));
        assertNotNull(store.noteState("sync", "ready_history_pending"));
        assertNull(store.noteState("sync", "ready_history_pending " + privateText));
        assertNull(store.noteRequest("POST", "/v1/command?key=" + privateText, "complete", 200, "ok", 50));
        assertFalse(new DiagnosticPhaseSampler().shouldRecord("render." + privateText, now));
    }
}
