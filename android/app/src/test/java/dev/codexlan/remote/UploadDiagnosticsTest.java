package dev.codexlan.remote;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.security.Principal;
import java.security.cert.Certificate;
import java.util.Random;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class UploadDiagnosticsTest {
    private static final class TestConnection extends HttpsURLConnection {
        boolean disconnected;
        TestConnection() throws Exception { super(new URL("https://192.168.101.1:9443")); }
        @Override public void disconnect() { disconnected = true; }
        @Override public boolean usingProxy() { return false; }
        @Override public void connect() {}
        @Override public String getCipherSuite() { return ""; }
        @Override public Certificate[] getLocalCertificates() { return null; }
        @Override public Certificate[] getServerCertificates() { return null; }
        @Override public Principal getPeerPrincipal() { return null; }
        @Override public Principal getLocalPrincipal() { return null; }
    }

    @Test public void retiringPollDefersDisconnectAndLeavesNewChannelAlive() throws Exception {
        RemoteApi owner = new RemoteApi("https://192.168.101.1:9443", "a".repeat(64), "device-token");
        RemoteApi poll = owner.readChannel();
        TestConnection old = new TestConnection();
        poll.registerConnection(old, poll.cancellationToken());
        java.util.List<Runnable> pending = new java.util.ArrayList<>();
        poll.retireReadChannel(pending::add);
        poll.retireReadChannel(pending::add);
        assertFalse(old.disconnected);
        assertEquals(1, pending.size());
        RemoteApi next = owner.readChannel();
        TestConnection fresh = new TestConnection();
        next.registerConnection(fresh, next.cancellationToken());
        pending.get(0).run();
        assertTrue(old.disconnected);
        assertFalse(fresh.disconnected);
        assertThrows(java.io.InterruptedIOException.class,
            () -> poll.call("GET", "/v1/state", null, null));
    }

    @Test public void cancellationAndUploadConnectionRegistrationShareOneBoundary() throws Exception {
        RemoteApi beforeRegistration = new RemoteApi("https://192.168.101.1:9443", "a".repeat(64), "device-token").readChannel();
        long oldToken = beforeRegistration.cancellationToken();
        beforeRegistration.cancel();
        TestConnection rejected = new TestConnection();
        try {
            beforeRegistration.registerConnection(rejected, oldToken);
            fail("A cancelled request must not enter the active connection set");
        } catch (java.io.InterruptedIOException expected) {
            assertFalse(rejected.disconnected);
        }

        RemoteApi afterRegistration = new RemoteApi("https://192.168.101.1:9443", "a".repeat(64), "device-token").readChannel();
        TestConnection active = new TestConnection();
        afterRegistration.registerConnection(active, afterRegistration.cancellationToken());
        afterRegistration.cancel();
        assertTrue(active.disconnected);
    }

    @Test public void notificationProgressRoundsSpeedAndShowsTimeOnlyWhenKnown() {
        assertEquals("0%", TransferActions.Task.progressLabel(0, 0, 4096, 0));
        assertEquals("25% · 重试 1", TransferActions.Task.progressLabel(25, 0, 4096, 1));
        assertEquals("25% · 1.3 KB/s · 剩 3 秒 · 重试 2",
            TransferActions.Task.progressLabel(25, 1280, 2561, 2));
        assertEquals("50% · 1.2 KB/s · 剩 2 秒", TransferActions.Task.progressLabel(50, 1279, 2558, 0));
        assertEquals("0% · 1.0 KB/s", TransferActions.Task.progressLabel(0, 1024, -1, 0));
        assertEquals("100% · 1024.0 KB/s", TransferActions.Task.progressLabel(100, 1048576, 0, 0));
    }

    @Test public void reconnectionWakesOnlyTheCurrentRetryForTheOriginalComputer() {
        var retry=new TransferActions.Retry();
        var attempts=new java.util.concurrent.atomic.AtomicInteger();
        Runnable timer=retry.schedule(attempts::incrementAndGet);
        retry.connected("original","other");
        assertEquals(0,attempts.get());
        retry.connected("original","original");
        retry.connected("original","original");
        timer.run();
        assertEquals(1,attempts.get());
        Runnable replaced=retry.schedule(attempts::incrementAndGet);
        Runnable latest=retry.schedule(attempts::incrementAndGet);
        replaced.run();
        assertEquals(1,attempts.get());
        latest.run();
        retry.connected("original","original");
        assertEquals(2,attempts.get());
        Runnable paused=retry.schedule(attempts::incrementAndGet);
        retry.clear();
        retry.connected("original","original");
        paused.run();
        assertEquals(2,attempts.get());
    }

    @Test public void switchingComputersCancelsOnlyTheirUploadChannelsAndKeepsLocalDrafts() throws Exception {
        String oldComputer = "a".repeat(64), otherComputer = "b".repeat(64);
        RemoteApi oldChannel = new RemoteApi("https://192.168.101.1:9443", oldComputer, "device-token").readChannel();
        RemoteApi otherChannel = new RemoteApi("https://192.168.1.2:9443", otherComputer, "device-token").readChannel();
        long oldToken = oldChannel.cancellationToken(), otherToken = otherChannel.cancellationToken();
        java.io.File original = new java.io.File("original-photo.jpg");
        ComposeAttachments.Item oldDraft = new ComposeAttachments.Item();
        oldDraft.computer = oldComputer;
        oldDraft.file = original;
        oldDraft.uploadChannel = oldChannel;
        ComposeAttachments.Item otherDraft = new ComposeAttachments.Item();
        otherDraft.computer = otherComputer;
        otherDraft.file = new java.io.File("other-photo.jpg");
        otherDraft.uploadChannel = otherChannel;

        ComposeAttachments.cancelUploadChannels(java.util.Arrays.asList(oldDraft, otherDraft), oldComputer);

        assertNotEquals(oldToken, oldChannel.cancellationToken());
        assertEquals(otherToken, otherChannel.cancellationToken());
        assertSame(original, oldDraft.file);
    }

    @Test public void tunnelRebuildCannotInterruptAnActiveUploadOrAdmitOneDuringShutdown() throws Exception {
        RemoteApi ui = new RemoteApi("https://192.168.101.1:9443", "a".repeat(64), "device-token");
        RemoteApi service = new RemoteApi("https://192.168.101.1:9443", "a".repeat(64), "device-token");
        boolean[] disconnected = {false};
        try (RemoteApi.UploadLease transfer = ui.beginUpload()) {
            assertFalse(service.rebuildWhenUploadsIdle(() -> { disconnected[0] = true; return true; }));
            assertFalse(disconnected[0]);
        }
        assertFalse(service.rebuildWhenUploadsIdle(() -> false));
        assertTrue(service.rebuildWhenUploadsIdle(() -> { disconnected[0] = true; return true; }));
        assertTrue(disconnected[0]);
        try {
            ui.beginUpload();
            fail("An upload must wait until the new tunnel is ready");
        } catch (IOException expected) {
            assertEquals("TUNNEL_RECONNECTING", RemoteApi.uploadCauseCode(expected));
        } finally { service.uploadNetworkReady(); }
        try (RemoteApi.UploadLease resumed = ui.beginUpload()) { assertTrue(service.hasActiveUploads()); }
        assertFalse(service.hasActiveUploads());
    }

    @Test public void stoppingNetworkRecoveryReleasesTheUploadAdmissionGate() throws Exception {
        RemoteApi ui = new RemoteApi("https://192.168.101.1:9443", "c".repeat(64), "device-token");
        RemoteApi service = new RemoteApi("https://192.168.101.1:9443", "c".repeat(64), "device-token");
        assertTrue(service.rebuildWhenUploadsIdle(() -> true));
        service.uploadNetworkReady();
        try (RemoteApi.UploadLease retry = ui.beginUpload()) {
            assertTrue(service.hasActiveUploads());
        }
        assertFalse(service.hasActiveUploads());
    }

    @Test public void stalledSendTimeoutIsLocalAndSuccessfulWritesResetItsClock() throws Exception {
        RemoteApi.UploadTrace trace = sending(4);
        long firstWrite = trace.lastSendProgress;
        assertFalse(trace.sendStalled(firstWrite + java.util.concurrent.TimeUnit.SECONDS.toNanos(59)));
        assertTrue(trace.sendStalled(firstWrite + java.util.concurrent.TimeUnit.SECONDS.toNanos(60)));
        RemoteApi.writeUpload(new ByteArrayInputStream(new byte[4]), new ByteArrayOutputStream(), trace, bytes -> {});
        assertFalse(trace.sendStalled(trace.lastSendProgress));
        trace.stallTimeout = true;
        String message = new RemoteApi.UploadException(trace, new SocketException("private socket details")).getMessage();
        assertTrue(message.contains("原因码：LOCAL_SEND_STALL_TIMEOUT"));
        assertTrue(message.contains("本机发送无进度超时：是"));
        assertFalse(message.contains("private"));
        trace.next(RemoteApi.UploadTrace.Stage.RECEIPT);
        assertFalse(trace.sendStalled(trace.lastSendProgress + java.util.concurrent.TimeUnit.MINUTES.toNanos(10)));
    }

    @Test public void separateOwnersShareUploadActivityUntilEveryTransferFinishes() throws Exception {
        RemoteApi composer = new RemoteApi("https://192.168.101.1:9443", "a".repeat(64), "device-token");
        RemoteApi service = new RemoteApi("https://192.168.101.1:9443/", "a".repeat(64), "device-token");
        RemoteApi otherAddress = new RemoteApi("https://192.168.1.2:9443", "a".repeat(64), "device-token");
        RemoteApi otherComputer = new RemoteApi("https://192.168.101.1:9443", "b".repeat(64), "device-token");
        assertFalse(service.hasActiveUploads());
        try (RemoteApi.UploadLease first = composer.readChannel().beginUpload()) {
            assertTrue(service.hasActiveUploads());
            assertFalse(otherAddress.hasActiveUploads());
            assertFalse(otherComputer.hasActiveUploads());
            try (RemoteApi.UploadLease second = composer.readChannel().beginUpload()) {
                first.close();
                first.close();
                assertTrue(service.hasActiveUploads());
            }
            assertFalse(service.hasActiveUploads());
        }
        assertFalse(service.hasActiveUploads());
        try (RemoteApi.UploadLease failed = composer.beginUpload()) {
            throw new IOException("injected failure");
        } catch (IOException expected) {
            assertFalse(service.hasActiveUploads());
        }
    }

    private static RemoteApi.UploadTrace sending(long size) {
        RemoteApi.UploadTrace trace = new RemoteApi.UploadTrace("https://192.168.101.1:9443", size);
        trace.next(RemoteApi.UploadTrace.Stage.CONNECT);
        trace.next(RemoteApi.UploadTrace.Stage.SEND);
        return trace;
    }

    @Test public void originalBytesArePreservedAndProgressCountsCompletedLocalWrites() throws Exception {
        byte[] original = new byte[2308328];
        new Random(42).nextBytes(original);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        RemoteApi.UploadTrace trace = sending(original.length);
        long[] lastProgress = {0};

        RemoteApi.writeUpload(new ByteArrayInputStream(original), output, trace, bytes -> {
            assertTrue(bytes > lastProgress[0]);
            assertEquals(output.size(), bytes);
            lastProgress[0] = bytes;
        });

        assertArrayEquals(original, output.toByteArray());
        assertEquals(original.length, trace.read);
        assertEquals(original.length, trace.sent);
        assertEquals(original.length, lastProgress[0]);
        assertEquals(0, trace.incompleteWriteBytes);
        assertTrue(trace.fileReadNanos >= 0);
        assertTrue(trace.socketWriteNanos >= trace.slowestWriteNanos);
        assertTrue(trace.progressNanos >= 0);
    }

    @Test public void interruptedBlockNeverBecomesAClaimOfCompleteOrAcknowledgedDelivery() throws Exception {
        RemoteApi.UploadTrace trace = sending(2308328);
        long[] outputAccepted = {0}, lastProgress = {0};
        OutputStream output = new OutputStream() {
            @Override public void write(int value) { throw new AssertionError("Expected a block write"); }
            @Override public void write(byte[] bytes, int offset, int length) throws IOException {
                if (outputAccepted[0] == 1835008) {
                    outputAccepted[0] += 1024;
                    throw new SocketException("write failed: EPIPE (Broken pipe); Bearer private-token");
                }
                outputAccepted[0] += length;
            }
        };

        try {
            RemoteApi.writeUpload(new ByteArrayInputStream(new byte[2308328]), output, trace,
                bytes -> lastProgress[0] = bytes);
            fail("The failed block must stop the upload");
        } catch (SocketException cause) {
            String message = new RemoteApi.UploadException(trace, cause).getMessage();
            assertTrue(message.contains("原因码：EPIPE"));
            assertTrue(message.contains("本机写入完成 1835008 / 2308328 字节（计数来自手机）"));
            assertTrue(message.contains("中断写入块 65536 字节"));
            assertTrue(message.contains("该块接收量未知"));
            assertFalse(message.contains("private-token"));
        }
        assertEquals(1836032, outputAccepted[0]);
        assertEquals(1835008, trace.sent);
        assertEquals(1835008, lastProgress[0]);
        assertEquals(1900544, trace.read);
        assertEquals(65536, trace.incompleteWriteBytes);
    }

    @Test public void causeDetailsExposeOnlyWhitelistedCodesAndTypes() {
        SocketException error = new SocketException("send failed; /private/photo.jpg?token=private-token");
        error.initCause(new IOException("write failed: ECONNRESET (Connection reset by peer); Bearer private-token"));
        RemoteApi.UploadTrace trace = sending(1024);
        trace.cancelRequested = true;
        trace.threadInterrupted = true;

        String message = new RemoteApi.UploadException(trace, error).getMessage();

        assertTrue(message.contains("原因码：ECONNRESET"));
        assertTrue(message.contains("异常链：SocketException -> IOException"));
        assertTrue(message.contains("本机取消请求：是；工作线程中断：是"));
        assertFalse(message.contains("private-token"));
        assertFalse(message.contains("/private/"));
        assertFalse(message.contains("photo.jpg"));
        assertFalse(message.contains("Bearer"));
    }

    @Test public void nestedTimeoutRemainsATransportFailureInsideTls() {
        javax.net.ssl.SSLException error = new javax.net.ssl.SSLException("private details");
        error.initCause(new SocketTimeoutException("private timeout address"));
        String message = new RemoteApi.UploadException(sending(1024), error).getMessage();
        assertTrue(message.startsWith("图片上传连接超时\n"));
        assertTrue(message.contains("原因码：SOCKET_TIMEOUT"));
        assertTrue(message.contains("SSLException -> SocketTimeoutException"));
        assertFalse(message.contains("private"));
    }

    @Test public void commonAndroidSocketFailuresStaySpecificWithoutEchoingMessages() {
        String[][] cases = {
            {"Connection reset by peer", "ECONNRESET"},
            {"Broken pipe", "EPIPE"},
            {"Socket is closed", "SOCKET_CLOSED"},
            {"Software caused connection abort", "ECONNABORTED"},
            {"Network is unreachable", "ENETUNREACH"},
            {"No route to host", "EHOSTUNREACH"},
            {"write failed: ETIMEDOUT (Connection timed out)", "ETIMEDOUT"},
            {"write failed: EBADF (Bad file descriptor)", "EBADF"},
            {"unexpected private server text", "SOCKET_ERROR"}
        };
        for (String[] row : cases) {
            SocketException cause = new SocketException(row[0] + "; Bearer private-token");
            assertEquals(row[0], row[1], RemoteApi.uploadCauseCode(cause));
            assertFalse(new RemoteApi.UploadException(sending(0), cause).getMessage().contains("private-token"));
        }
    }

    @Test public void cyclicCauseChainsAreBoundedAndHttpStatusIsRetained() {
        IOException first = new IOException("private first");
        SocketException second = new SocketException("private second");
        first.initCause(second);
        second.initCause(first);
        String message = new RemoteApi.UploadException(sending(1024), first).getMessage();
        assertTrue(message.contains("异常链：IOException -> SocketException\n"));
        assertFalse(message.contains("private"));

        RemoteApi.UploadTrace trace = sending(1024);
        trace.status = 403;
        RemoteApi.UploadException denied = new RemoteApi.UploadException(trace,
            new RemoteApi.ApiException(403, "Bearer private-token"));
        assertEquals(403, denied.status);
        assertTrue(denied.getMessage().contains("原因码：HTTP_403"));
        assertTrue(denied.getMessage().contains("HTTP 403"));
        assertFalse(denied.getMessage().contains("private-token"));
    }

    @Test public void uploadRejectionUsesOnlyKnownServerReasonsAndRetainsHttpStatus() {
        String capacity = RemoteApi.uploadResponseMessage(429, "UPLOAD_CAPACITY");
        assertEquals("电脑上传通道已满，请稍后重试", capacity);
        assertEquals("相同上传编号仍在处理中，请稍后重试",
            RemoteApi.uploadResponseMessage(409, "UPLOAD_ID_IN_PROGRESS"));

        RemoteApi.ApiException parsed = RemoteApi.uploadError(429,
            "{\"error\":\"电脑上传通道已满，请稍后重试\",\"reason\":\"UPLOAD_CAPACITY\"}");
        assertEquals(429, parsed.status);
        assertEquals(capacity, parsed.getMessage());

        RemoteApi.UploadTrace trace = sending(1024);
        trace.status = 429;
        RemoteApi.UploadException rejected = new RemoteApi.UploadException(trace,
            parsed);

        assertEquals(429, rejected.status);
        assertTrue(rejected.getMessage().startsWith(capacity + "\n"));
        assertTrue(rejected.getMessage().contains("原因码：HTTP_429"));
        assertTrue(rejected.getMessage().contains("HTTP 429"));
        assertEquals("电脑暂时无法接收本次上传，请稍后重试",
            RemoteApi.uploadResponseMessage(429, "unknown private server detail"));
        assertFalse(rejected.getMessage().contains("private"));
    }

    @Test public void gatewayQueueResponseAndLegacyFallbackRemainDistinct() throws Exception {
        try (var input = getClass().getResourceAsStream("/upload-capacity.json")) {
            assertNotNull(input);
            String json = new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            RemoteApi.ApiException full = RemoteApi.uploadError(429, json);
            assertEquals(429, full.status);
            assertEquals("电脑上传通道已满，请稍后重试\n电脑端接收状态：未结束 2 条；最久空闲 8 秒；单条最多已收 16 字节",
                full.getMessage());
            JSONObject body = new JSONObject(json).put("activeUploads", new org.json.JSONArray());
            assertEquals("电脑上传通道已满，请稍后重试", RemoteApi.uploadError(429, body.toString()).getMessage());
            body.remove("reason");
            body.remove("activeUploads");
            assertEquals("电脑上传队列已满，请稍后重试", RemoteApi.uploadError(429, body.toString()).getMessage());
        }
    }

    @Test public void capacityDiagnosticsExposeOnlyActiveStreamTimingAndByteCounts() {
        RemoteApi.ApiException parsed = RemoteApi.uploadError(429,
            "{\"reason\":\"UPLOAD_CAPACITY\",\"activeUploads\":["
                + "{\"idleMs\":8200,\"receivedBytes\":1700,\"name\":\"private.png\",\"id\":\"private-id\"},"
                + "{\"idleMs\":300,\"receivedBytes\":64}]}");
        assertTrue(parsed.getMessage().contains("未结束 2 条"));
        assertTrue(parsed.getMessage().contains("最久空闲 8 秒"));
        assertTrue(parsed.getMessage().contains("单条最多已收 1700 字节"));
        assertFalse(parsed.getMessage().contains("private.png"));
        assertFalse(parsed.getMessage().contains("private-id"));
    }

    @Test public void unknown429KeepsOnlyBoundedSanitizedServerDiagnostics() throws Exception {
        JSONObject legacyBody = new JSONObject()
            .put("error", "已有文件正在上传，请稍后\t重试\u202e")
            .put("reason", "UPLOAD_LIMIT")
            .put("activeUploads", new org.json.JSONArray().put(new JSONObject()
                .put("idleMs", 9000).put("receivedBytes", 2048)));
        RemoteApi.ApiException legacy = RemoteApi.uploadError(429, legacyBody.toString());
        assertTrue(legacy.getMessage().startsWith("已有文件正在上传，请稍后 重试"));
        assertTrue(legacy.getMessage().contains("电脑端原因码：UPLOAD_LIMIT"));
        assertFalse(legacy.getMessage().contains("\u202e"));
        assertFalse(legacy.getMessage().contains("未结束"));

        String longError = "电脑暂时无法接收".repeat(30);
        RemoteApi.ApiException bounded = RemoteApi.uploadError(429,
            new JSONObject().put("error", longError).put("reason", "RATE_LIMIT").toString());
        assertTrue(bounded.getMessage().startsWith(longError.substring(0, 160)));
        assertTrue(bounded.getMessage().contains("电脑端原因码：RATE_LIMIT"));
        assertTrue(bounded.getMessage().length() < 220);

        RemoteApi.ApiException unsafe = RemoteApi.uploadError(429,
            new JSONObject().put("error", "C:\\Users\\private\\photo.png Bearer secret-token")
                .put("reason", "RATE\nLIMIT").put("detail", "must not be echoed").toString());
        assertEquals("电脑暂时无法接收本次上传，请稍后重试", unsafe.getMessage());
        assertFalse(unsafe.getMessage().contains("private"));
        assertFalse(unsafe.getMessage().contains("secret"));
        assertFalse(unsafe.getMessage().contains("must not be echoed"));
    }
}
