package dev.codexlan.remote;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class ConnectionRecoveryTest {
    @Test public void virtualAddressProgressShowsElapsedTimeAndDesktopHint() {
        assertEquals("分配中…", EasyTierVpnService.waitingForAddress("分配中", 999));
        assertEquals("分配中 · 已等待 9 秒", EasyTierVpnService.waitingForAddress("分配中", 9999));
        String hint = EasyTierVpnService.waitingForAddress("分配中", 10000);
        assertTrue(hint.contains("10 秒"));
        assertTrue(hint.contains("电脑端手机连接服务"));
    }
    @Test public void easyTierProbesOnlyThePairedSessionUnlessThePluginIsOlder() throws Exception {
        java.util.List<String> paths = new java.util.ArrayList<>();
        DirectConnection.verifySession((path, timeout) -> {
            paths.add(path);
            return new JSONObject().put("authenticated", true);
        });
        assertEquals(java.util.List.of("/v1/session"), paths);
        paths.clear();
        DirectConnection.verifySession((path, timeout) -> {
            paths.add(path);
            if (path.equals("/v1/session")) throw new RemoteApi.ApiException(404, "old plugin");
            return new JSONObject().put("threads", new JSONArray());
        });
        assertEquals(java.util.List.of("/v1/session", "/v1/threads"), paths);
        for (int status : new int[]{401,403,429,503}) {
            RemoteApi.ApiException error = assertThrows(RemoteApi.ApiException.class, () ->
                DirectConnection.verifySession((path, timeout) -> {
                    assertEquals("/v1/session", path);
                    throw new RemoteApi.ApiException(status, "denied");
                }));
            assertEquals(status, error.status);
        }
        assertThrows(RemoteApi.ApiException.class, () -> DirectConnection.verifySession(
            (path, timeout) -> new JSONObject().put("authenticated", false)));
    }

    @Test public void lateEasyTierRoutesMaySettleWithoutResettingTheVpn() {
        Exception timeout = new java.net.SocketTimeoutException();
        assertTrue(ReconnectPolicy.waitForEasyTier(timeout, 30000));
        assertTrue(ReconnectPolicy.waitForEasyTier(new java.net.NoRouteToHostException(), 44000));
        assertFalse(ReconnectPolicy.waitForEasyTier(timeout, 45000));
        assertFalse(ReconnectPolicy.waitForEasyTier(new RemoteApi.ApiException(401,"denied"), 100));
        assertFalse(ReconnectPolicy.waitForEasyTier(new javax.net.ssl.SSLPeerUnverifiedException("pin"), 100));
        assertTrue(ConnectionFailure.describe(timeout).contains("超时"));
    }

    @Test public void reopeningRetriesInterruptedSyncButLeavesPauseAndHealthySessionsAlone() {
        assertTrue(SessionService.restartOnForeground(SessionService.ConnectionPhase.ERROR, false));
        assertTrue(SessionService.restartOnForeground(SessionService.ConnectionPhase.WAITING, false));
        assertTrue(SessionService.restartOnForeground(SessionService.ConnectionPhase.CONNECTING, true));
        assertFalse(SessionService.restartOnForeground(SessionService.ConnectionPhase.CONNECTING, false));
        assertFalse(SessionService.restartOnForeground(SessionService.ConnectionPhase.PAUSED, true));
        assertFalse(SessionService.restartOnForeground(SessionService.ConnectionPhase.CONNECTED, true));
    }
    @Test public void lanShortcutUsesAdvertisedAndRememberedAddressesWithoutSavingThemFirst() throws Exception {
        JSONObject saved = new JSONObject().put("address","https://192.168.101.1:9443").put("lastMode","easytier")
            .put("addresses",new JSONObject().put("lan","192.168.0.2:9443"));
        JSONObject hints = new JSONObject().put("lan","192.168.0.3:10443");
        String before = saved.toString();
        assertEquals(java.util.List.of("https://192.168.0.3:10443","https://192.168.0.2:9443"),
            DirectConnection.lanTargets(saved, hints));
        assertEquals(before, saved.toString());
        assertEquals(java.util.List.of("https://192.168.0.2:9443"),
            DirectConnection.lanTargets(saved, hints.put("lan","https://example.com")));
    }
    @Test public void picturePreviewUsesTheAvailableScreenOnTabletsAndPhones() {
        assertEquals(2202, ChatFiles.imageWidth(2560,1600));
        assertEquals(1015, ChatFiles.imageWidth(1080,2400));
    }
    @Test public void staleListViewPositionsAreRejectedInsteadOfCrashingTheAdapter() {
        assertEquals(-1, MainActivity.safeListPosition(97, 9));
        assertEquals(0, MainActivity.safeListPosition(0, 9));
        assertEquals(8, MainActivity.safeListPosition(8, 9));
        assertEquals(-1, MainActivity.safeListPosition(-1, 9));
    }
    @Test public void handoverWaitsForReplacementAndSurvivesLongVpnSessions() {
        ReconnectPolicy policy = new ReconnectPolicy();
        assertTrue(policy.claim(100));
        policy.interrupted("easytier", 300);
        assertEquals(0, policy.attempts());
        assertTrue(policy.settling("easytier", 1799));
        assertFalse(policy.settling("easytier", 1800));
        assertFalse(policy.pending("natpierce"));
        assertFalse(ReconnectPolicy.mayRestore(false, policy.pending("easytier"), true, true));
        policy.reset();
        assertFalse(policy.settling("easytier", 900000));
        assertTrue(ReconnectPolicy.mayRestore(false, policy.pending("easytier"), true, false));
        policy.clearHandover();
        assertFalse(ReconnectPolicy.mayRestore(false, policy.pending("easytier"), true, false));
    }

    @Test public void pendingHandoverDoesNotFollowAModeSwitch() {
        ReconnectPolicy policy = new ReconnectPolicy();
        policy.interrupted("natpierce", 10);
        assertFalse(policy.pending("lan"));
        assertFalse(policy.settling("easytier", 20));
        policy.interrupted("easytier", 30);
        assertFalse(policy.pending("natpierce"));
        assertTrue(policy.pending("easytier"));
    }

    @Test public void waitingAndPausedAreNotFailuresOrActiveConnections() throws Exception {
        JSONObject cached = new JSONObject().put("online", true);
        assertEquals("offline", UsagePresentation.connection(cached, null, SessionService.ConnectionPhase.WAITING));
        assertEquals("offline", UsagePresentation.connection(cached, null, SessionService.ConnectionPhase.PAUSED));
        assertEquals("error", UsagePresentation.connection(cached, null, SessionService.ConnectionPhase.ERROR));
    }

    @Test public void backgroundRestoreRequiresActiveDemandAndAnAvailableNetwork() {
        assertFalse(ReconnectPolicy.mayRestore(false, false, true, false));
        assertTrue(ReconnectPolicy.mayRestore(false, true, true, false));
        assertTrue(ReconnectPolicy.mayRestore(true, false, true, false));
        assertFalse(ReconnectPolicy.mayRestore(false, true, false, false));
        assertFalse(ReconnectPolicy.mayRestore(false, true, true, true));
        assertFalse(ReconnectPolicy.mayRestore(true, true, true, true));
    }

    @Test public void missedTunnelCheckIsStillEligibleAfterFastRetries() {
        Exception timeout = new java.net.SocketTimeoutException();
        for (String mode : new String[]{"easytier", "natpierce"}) {
            assertFalse(ReconnectPolicy.shouldCheckTunnel(2, mode, timeout));
            assertTrue(ReconnectPolicy.shouldCheckTunnel(3, mode, timeout));
            assertTrue(ReconnectPolicy.shouldCheckTunnel(6, mode, timeout));
            assertFalse(ReconnectPolicy.shouldCheckTunnel(6, mode, new RemoteApi.ApiException(401,"denied")));
            assertFalse(ReconnectPolicy.shouldCheckTunnel(6, mode, new RemoteApi.ApiException(503,"busy")));
            assertFalse(ReconnectPolicy.shouldCheckTunnel(6, mode, new javax.net.ssl.SSLPeerUnverifiedException("pin")));
        }
        assertFalse(ReconnectPolicy.shouldCheckTunnel(6, "lan", timeout));
    }

    private static byte[] gzip(byte[] plain) throws Exception {
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        try (java.util.zip.GZIPOutputStream gzip = new java.util.zip.GZIPOutputStream(bytes)) {
            gzip.write(plain);
        }
        return bytes.toByteArray();
    }
    @Test public void gzipChecksActualLimitAndValidatesTrailerEvenWhenBufferIsFull() throws Exception {
        byte[] plain = new byte[4096];
        byte[] data = gzip(plain);
        assertArrayEquals(plain, BoundedGzip.inflate(data, plain.length, "limit"));
        assertEquals("limit", assertThrows(java.io.IOException.class,
            () -> BoundedGzip.inflate(data, plain.length - 1, "limit")).getMessage());
        byte[] corrupt = data.clone();
        corrupt[corrupt.length - 8] ^= 1;
        assertThrows(java.io.IOException.class, () -> BoundedGzip.inflate(corrupt, plain.length, "limit"));
        java.util.Arrays.fill(data, data.length - 4, data.length, (byte) 0xff);
        assertThrows(java.io.IOException.class, () -> BoundedGzip.inflate(data, plain.length, "limit"));
        assertThrows(java.io.IOException.class, () -> BoundedGzip.inflate(new byte[2], 10, "limit"));
    }
    @Test public void gzipAccountsForAllMembersAndGrowsBeyondTheInitialHint() throws Exception {
        byte[] first = gzip(new byte[8192]), last = gzip(new byte[]{42});
        byte[] joined = java.nio.ByteBuffer.allocate(first.length + last.length).put(first).put(last).array();
        assertEquals(42, BoundedGzip.inflate(joined, 8193, "limit")[8192]);
        assertThrows(java.io.IOException.class, () -> BoundedGzip.inflate(joined, 8192, "limit"));
        byte[] plain = new byte[1024 * 1024 + 51];
        plain[plain.length - 1] = 42;
        assertArrayEquals(plain, BoundedGzip.inflate(gzip(plain), 8 * 1024 * 1024, "limit"));
    }
    @Test public void compressedStateCannotExceedEightMiBOrConsumeTheNextFrame() throws Exception {
        byte[] data = gzip(new byte[8 * 1024 * 1024 + 1]);
        byte[] wire = java.nio.ByteBuffer.allocate(data.length + 8).putInt(data.length).put(data).putInt(0).array();
        var input = new java.io.DataInputStream(new java.io.ByteArrayInputStream(wire));
        assertEquals("同步帧过大", assertThrows(java.io.IOException.class, () -> RemoteApi.readFrame(input)).getMessage());
        assertNull(RemoteApi.readFrame(input));
    }
    @Test public void orderedStreamSeparatesHeartbeatsAndRejectsTruncatedFrames() throws Exception {
        byte[] bytes = gzip("{\"version\":42}".getBytes("UTF-8"));
        java.io.ByteArrayOutputStream wire = new java.io.ByteArrayOutputStream();
        java.io.DataOutputStream out = new java.io.DataOutputStream(wire);
        out.writeInt(0);
        out.writeInt(bytes.length);
        out.write(bytes);
        out.writeInt(Integer.MAX_VALUE);
        out.writeInt(100);
        java.io.DataInputStream input = new java.io.DataInputStream(new java.io.ByteArrayInputStream(wire.toByteArray()));
        assertNull(RemoteApi.readFrame(input));
        assertEquals(42, RemoteApi.readFrame(input).getInt("version"));
        try { RemoteApi.readFrame(input); fail(); } catch (java.io.IOException expected) {}
        try { RemoteApi.readFrame(input); fail(); } catch (java.io.EOFException expected) {}
    }
    @Test public void onlyFirstTransientFailureCanKeepVerifiedState() {
        Exception timeout = new java.net.SocketTimeoutException();
        assertTrue(ReconnectPolicy.confirmSilently(timeout, 1, true));
        assertTrue(ReconnectPolicy.confirmSilently(new RemoteApi.ApiException(503, "busy"), 1, true));
        assertFalse(ReconnectPolicy.confirmSilently(timeout, 2, true));
        assertFalse(ReconnectPolicy.confirmSilently(timeout, 1, false));
        assertFalse(ReconnectPolicy.confirmSilently(new RemoteApi.ApiException(401, "denied"), 1, true));
        assertFalse(ReconnectPolicy.confirmSilently(new javax.net.ssl.SSLPeerUnverifiedException("wrong host"), 1, true));
    }

    @Test public void commandTransportErrorsAreUncertainButRefusalAndValidationAreNot() {
        assertTrue(ConnectionFailure.commandUnconfirmed(new java.io.IOException("unexpected end of stream")));
        assertTrue(ConnectionFailure.commandUnconfirmed(new RemoteApi.ApiException(409,"unexpected end of stream")));
        assertTrue(ConnectionFailure.commandUnconfirmed(new RemoteApi.ApiException(504,"timeout")));
        assertFalse(ConnectionFailure.commandUnconfirmed(new RemoteApi.NotSent(new java.net.ConnectException())));
        assertFalse(ConnectionFailure.commandUnconfirmed(new RemoteApi.ApiException(409,"invalid message")));
        assertFalse(ConnectionFailure.commandUnconfirmed(new RemoteApi.ApiException(403,"denied")));
        assertFalse(ConnectionFailure.commandUnconfirmed(new javax.net.ssl.SSLPeerUnverifiedException("wrong host")));
    }

    @Test public void resumeOnlyAnEstablishedTransportLossOutsideCooldown() {
        assertTrue(ReconnectPolicy.resumeStream(new java.io.EOFException(),100,0));
        assertTrue(ReconnectPolicy.resumeStream(new java.io.IOException("unexpected end of stream"),100,100));
        assertTrue(ReconnectPolicy.resumeStream(new java.net.SocketTimeoutException(),101,100));
        assertFalse(ReconnectPolicy.resumeStream(new java.net.SocketException(),99,100));
        assertFalse(ReconnectPolicy.resumeStream(new java.io.IOException("invalid frame"),100,0));
        assertFalse(ReconnectPolicy.resumeStream(new RemoteApi.ApiException(401,"denied"),100,0));
        assertFalse(ReconnectPolicy.resumeStream(new javax.net.ssl.SSLPeerUnverifiedException("wrong certificate"),100,0));
        assertFalse(ReconnectPolicy.resumeStream(new MobileState.SnapshotRequired("stale"),100,0));
    }

    @Test public void foregroundRetryIsImmediateThenBacksOffAndHonorsRateLimits() {
        long[] delays = {0, 1000, 3000, 8000, 15000, 30000, 30000};
        for (int i = 0; i < delays.length; i++) {
            assertEquals(delays[i], ReconnectPolicy.syncDelay(i+1, true, false));
        }
        assertTrue(ReconnectPolicy.syncDelay(1, true, true) >= 3000);
        assertTrue(ReconnectPolicy.syncDelay(1, false, false) >= 2000);
    }

    @Test public void foregroundWakeSkipsFreshDataButRouteChangesWakeImmediately() {
        assertFalse(ReconnectPolicy.shouldWakePoll(false, 3999, 1000));
        assertTrue(ReconnectPolicy.shouldWakePoll(false, 4000, 1000));
        assertTrue(ReconnectPolicy.shouldWakePoll(true, 1001, 1000));
    }

    @Test public void longOutageAllowsThrottledLanRecoveryOnlyWhileVisible() {
        assertFalse(ReconnectPolicy.shouldFindLan(1,true,40000,0));
        assertTrue(ReconnectPolicy.shouldFindLan(2,false,40000,0));
        assertFalse(ReconnectPolicy.shouldFindLan(3,true,40001,40000));
        assertFalse(ReconnectPolicy.shouldFindLan(9,false,70000,40000));
        assertFalse(ReconnectPolicy.shouldFindLan(9,true,69999,40000));
        assertTrue(ReconnectPolicy.shouldFindLan(9,true,70000,40000));
    }

    @Test public void tunnelRequiresTwoFailuresOnTheSameRoute() {
        int[] attempts = {0};
        ReconnectPolicy.GatewayCheck failed = () -> {
            attempts[0]++;
            throw new java.net.SocketTimeoutException();
        };
        assertTrue(ReconnectPolicy.confirmedRouteLoss(failed, () -> true));
        assertEquals(2, attempts[0]);
        attempts[0] = 0;
        assertFalse(ReconnectPolicy.confirmedRouteLoss(failed, () -> attempts[0] == 0));
        assertEquals(1, attempts[0]);
        attempts[0] = 0;
        assertFalse(ReconnectPolicy.confirmedRouteLoss(() -> {
            if (attempts[0]++ == 0) throw new java.net.ConnectException();
        }, () -> true));
        assertEquals(2, attempts[0]);
        assertFalse(ReconnectPolicy.confirmedRouteLoss(() -> { throw new RemoteApi.ApiException(503,"busy"); }, () -> true));
        assertFalse(ReconnectPolicy.confirmedRouteLoss(() -> { throw new java.security.cert.CertificateException(); }, () -> true));
    }

    @Test(expected = MobileState.SnapshotRequired.class)
    public void mismatchedBaselineRequestsFreshData() throws Exception {
        MobileState.merge(new JSONObject().put("version", 5), new JSONObject().put("sync","delta").put("baseVersion", 2));
    }

    @Test(expected = MobileState.SnapshotRequired.class)
    public void missingTurnRequestsFreshData() throws Exception {
        JSONObject thread = new JSONObject().put("id","a").put("ready",true).put("turnOrder",new JSONArray().put("missing"));
        MobileState.merge(new JSONObject().put("version", 5),
            new JSONObject().put("sync","delta").put("baseVersion",5).put("threads",new JSONArray().put(thread)));
    }

    @Test public void onlyTransientFailuresRetryWithoutUserIntervention() {
        assertTrue(ReconnectPolicy.retryUpload(new java.io.EOFException()));
        assertTrue(ReconnectPolicy.retryUpload(new RemoteApi.ApiException(429,"busy")));
        assertFalse(ReconnectPolicy.retryUpload(new RemoteApi.ApiException(507,"disk full")));
        assertFalse(ReconnectPolicy.retryUpload(new java.io.FileNotFoundException()));
        assertFalse(ReconnectPolicy.retryUpload(new javax.net.ssl.SSLHandshakeException("invalid certificate")));
        assertTrue(ReconnectPolicy.retryAfterCooldown(new java.net.ConnectException()));
        assertTrue(ReconnectPolicy.retryAfterCooldown(new RemoteApi.ApiException(503, "offline")));
        assertTrue(ReconnectPolicy.retryAfterCooldown(new RemoteApi.ApiException(429, "busy")));
        assertFalse(ReconnectPolicy.retryAfterCooldown(new RemoteApi.ApiException(401, "denied")));
        assertFalse(ReconnectPolicy.retryAfterCooldown(new javax.net.ssl.SSLHandshakeException("invalid certificate")));
    }
    @Test public void savedEasyTierRouteUsesConfiguredComputerAndPreservesCustomPort() throws Exception {
        JSONObject vpn = new JSONObject().put("dhcp", true).put("networkCidr", "192.168.101.1/24");
        assertEquals("https://192.168.101.1:9443", NetworkSettings.easyTierTarget(vpn, ""));
        assertEquals("https://192.168.101.1:19473", NetworkSettings.easyTierTarget(vpn, "192.168.101.1:19473"));
        assertEquals("https://192.168.101.1:9443", NetworkSettings.easyTierTarget(vpn, "https://10.126.126.1:19473"));
        vpn.put("computer", "192.168.101.3:19474");
        assertEquals("https://192.168.101.3:19474", NetworkSettings.easyTierTarget(vpn, "192.168.101.1:19473"));
        assertEquals("https://10.90.0.1:19473", NetworkSettings.easyTierTarget(
            new JSONObject().put("cidr", "10.90.0.2/24"), "10.90.0.1:19473"));
    }
    @Test public void dhcpWaitsForPeerAddressesBeforeBindingOnlyTheConfiguredSubnet() throws Exception {
        EasyTierProfile profile = new EasyTierProfile("test", "", "192.168.101.1/24", "tcp://example.org:11010", true);
        JSONObject ip = new JSONObject().put("address", "10.126.126.1").put("network_length", 24);
        assertNull(profile.assigned(ip, profile.address, 55_000));
        assertNull(profile.assigned(ip, profile.address, 1));
        Exception timeout = assertThrows(Exception.class, () -> profile.assigned(ip, profile.address, 0));
        assertTrue(timeout.getMessage().contains("10.126.126.1/24"));
        assertTrue(timeout.getMessage().contains("192.168.101.0/24"));
        assertThrows(Exception.class, () -> profile.assigned(ip));
        ip.put("address", "192.168.101.2");
        EasyTierProfile assigned = profile.assigned(ip, profile.address, 42_000);
        assertEquals("192.168.101.0", assigned.subnet);
        assertEquals(24, assigned.prefix);
        assertTrue(assigned.containsComputer(profile.address));
        assertFalse(assigned.containsComputer("10.126.126.1"));
        assertEquals("192.168.101.3", profile.assigned(ip.put("address", "192.168.101.3"), profile.address, 0).address);
        assertThrows(Exception.class, () -> profile.assigned(ip.put("address", "10.126.126.1"), profile.address, 0));
    }
    @Test public void dhcpNeverBindsTheComputerOrAcceptsBadPrefixesAndStaticAddressesFailFast() throws Exception {
        String peers = "tcp://example.org:11010";
        EasyTierProfile profile = new EasyTierProfile("test", "", "192.168.101.1/24", peers, true);
        JSONObject ip = new JSONObject().put("address", "192.168.101.3").put("network_length", 24);
        assertNull(profile.assigned(ip, "192.168.101.3", 5000));
        assertThrows(Exception.class, () -> profile.assigned(ip, "192.168.101.3", 0));
        ip.put("network_length", 25);
        assertNull(profile.assigned(ip, profile.address, 5000));
        assertThrows(Exception.class, () -> profile.assigned(ip, profile.address, 0));
        ip.put("network_length", 0x100000018L);
        assertThrows(Exception.class, () -> profile.assigned(ip, profile.address, 5000));
        ip.put("network_length", 24).put("address", "bad");
        assertThrows(Exception.class, () -> profile.assigned(ip, profile.address, 5000));
        EasyTierProfile fixed = new EasyTierProfile("test", "", "192.168.101.2/24", peers);
        ip.put("address", "10.126.126.1");
        assertThrows(Exception.class, () -> fixed.assigned(ip, profile.address, 5000));
        assertEquals(fixed.address, fixed.assigned(ip.put("address", fixed.address), profile.address, 5000).address);
        assertTrue(fixed.toml().contains("\nipv4 = \"192.168.101.2/24\""));
    }
    @Test public void onlyFailedBridgeInitializationShowsDesktopRecoveryHint() throws Exception {
        JSONObject chat = new JSONObject().put("liveSyncStage", "bridge").put("liveSyncStatus", "connecting");
        assertFalse(MobileState.bridgeUnavailable(chat));
        assertTrue(MobileState.bridgeUnavailable(chat.put("liveSyncStatus", "retrying")));
        assertFalse(MobileState.bridgeUnavailable(chat.put("ready", true)));
        assertFalse(MobileState.bridgeUnavailable(chat.put("ready", false).put("liveSyncStage", "snapshot")));
    }
    @Test public void automaticTunnelStartsAreSerializedAndBackOffUntilVerified() {
        ReconnectPolicy recovery = new ReconnectPolicy();
        long now = 100;
        for (long delay : new long[]{3000,6000,12000}) {
            assertTrue(recovery.claim(now));
            assertFalse(recovery.claim(now + delay - 1));
            now += delay;
        }
        assertTrue(recovery.exhausted());
        assertFalse(recovery.claim(now + 60000));
        recovery.reset();
        assertFalse(recovery.exhausted());
        assertTrue(recovery.claim(now));
        assertFalse(recovery.claim(now+2999));
        assertEquals(650,ReconnectPolicy.lanDelay(1));
        assertEquals(10000,ReconnectPolicy.lanDelay(100));
    }
    @Test public void easyTierChatTargetMustBeAnotherHostInTheAssignedSubnet() throws Exception {
        EasyTierProfile phone = new EasyTierProfile("test","key","192.168.101.2/24","tcp://example.org:11010");
        assertTrue(phone.containsComputer("192.168.101.1:9443"));
        assertFalse(phone.containsComputer("192.168.101.2"));
        assertFalse(phone.containsComputer("192.168.101.255"));
        assertFalse(phone.containsComputer("192.168.1.1"));
    }
    @Test public void onlyTransportLossTriggersATunnelRebuild() {
        assertTrue(ReconnectPolicy.transportFailed(new Exception(new java.net.SocketTimeoutException())));
        assertTrue(ReconnectPolicy.transportFailed(new java.net.ConnectException()));
        javax.net.ssl.SSLHandshakeException interrupted = new javax.net.ssl.SSLHandshakeException("Connection closed by peer");
        assertTrue(ReconnectPolicy.transportFailed(interrupted));
        assertTrue(ConnectionFailure.describe(interrupted).contains("连接中断"));
        interrupted.initCause(new java.security.cert.CertificateException());
        assertFalse(ReconnectPolicy.transportFailed(interrupted));
        assertFalse(ReconnectPolicy.transportFailed(new javax.net.ssl.SSLHandshakeException("invalid certificate")));
        assertFalse(ReconnectPolicy.transportFailed(new java.io.IOException(new RemoteApi.ApiException(401,"denied"))));
        assertFalse(ReconnectPolicy.transportFailed(new org.json.JSONException("bad payload")));
    }
    @Test public void requestPhaseUsesProxyClockAndRetryCountIndependentlyOfTurnClock() throws Exception {
        JSONObject status = new JSONObject().put("startedAtMs",1000).put("attempts",4).put("autoRetries",2)
            .put("model","gpt-6").put("phase","waiting").put("additional",1).put("estimatedOutputTokens",1200);
        assertEquals("等待上游返回",RequestStatus.phase(status));
        assertEquals(0xff60a5fa,RequestStatus.color("waiting"));
        assertEquals("gpt-6 · 1m07s · 第 4 次 · +1",RequestStatus.metadata(status,68000));
        assertEquals("正在重试 ×2",RequestStatus.phase(status.put("phase","retrying")));
        assertEquals("正在生成",RequestStatus.phase(status.put("phase","generating")));
        assertEquals("gpt-6 · 1m07s · ~1.2k tok · +1",RequestStatus.metadata(status,68000));
        assertEquals("19分钟 17秒",RequestStatus.duration(1157000,true));
        assertEquals("0s",RequestStatus.duration(-1000,false));
        JSONObject live = new JSONObject().put("threads",new JSONArray().put(new JSONObject().put("requestStatus",status)));
        assertFalse(MobileState.offline(live).getJSONArray("threads").getJSONObject(0).has("requestStatus"));
        assertTrue(live.getJSONArray("threads").getJSONObject(0).has("requestStatus"));
    }
    @Test public void activeRelayComesFromThisRequestEvenWhenTheRouteStaysTheSame() throws Exception {
        JSONObject request=new JSONObject().put("model","cpx-route-abc/gpt-6.3-astra").put("startedAtMs",1000)
            .put("relayName","渠道甲").put("firstTokenMs",1250);
        assertEquals("渠道甲 · GPT-6.3 Astra · 12s",RequestStatus.modelAndTime(request,13000));
        assertTrue(RequestStatus.details(request,13000).contains("1.25 秒"));
        request.put("relayName","渠道乙");
        assertEquals("渠道乙 · GPT-6.3 Astra · 13s",RequestStatus.metadata(request,14000));
        request.remove("relayName");
        assertEquals("GPT-6.3 Astra · 14s",RequestStatus.metadata(request,15000));
    }
    @Test public void lanDiscoveryAcceptsOnlyTheAdvertisingPeerAndCurrentQuery() throws Exception {
        JSONObject reply=new JSONObject().put("type","codex-lan-desktop").put("protocol",1).put("nonce","request")
            .put("address","https://192.168.1.8:9443").put("fingerprint","a".repeat(64));
        assertTrue(LanDiscovery.validReply(reply,"request","192.168.1.8"));
        assertFalse(LanDiscovery.validReply(reply,"old","192.168.1.8"));
        assertFalse(LanDiscovery.validReply(reply,"request","192.168.1.9"));
        for (String address : new String[]{"http://192.168.1.8:9443", "https://192.168.1.8:65536", "https://192.168.1.8:9443/api", "https://name@192.168.1.8:9443"}) {
            assertFalse(LanDiscovery.validReply(reply.put("address",address),"request","192.168.1.8"));
        }
    }
    @Test public void restoringLastVerifiedRouteKeepsOtherAddressesAndHonorsManualDisconnect() throws Exception {
        String lan="https://192.168.1.8:9443", vpn="https://10.1.0.2:9443";
        JSONObject saved=NetworkSettings.verifiedProfile(new JSONObject().put("address",lan),"lan","natpierce",vpn);
        assertEquals("natpierce",NetworkSettings.restoredMode(saved,"easytier","lan"));
        assertEquals(lan,saved.getJSONObject("addresses").getString("lan"));
        assertTrue(NetworkSettings.shouldRestoreVpn("natpierce",""));
        assertFalse(NetworkSettings.shouldRestoreVpn("natpierce","natpierce"));
        assertFalse(NetworkSettings.shouldRestoreVpn("easytier","easytier"));
        assertTrue(NetworkSettings.shouldRestoreVpn("easytier","natpierce"));
        assertTrue(NetworkSettings.shouldOfferEasyTierReconnect("easytier",false,true));
        assertFalse(NetworkSettings.shouldOfferEasyTierReconnect("easytier",true,true));
        assertFalse(NetworkSettings.shouldOfferEasyTierReconnect("easytier",false,false));
        assertFalse(NetworkSettings.shouldOfferEasyTierReconnect("natpierce",false,true));
        NetworkSettings.verifiedProfile(saved,"natpierce","lan",lan);
        assertEquals("lan",NetworkSettings.restoredMode(saved,"natpierce",""));
        assertEquals(vpn,saved.getJSONObject("addresses").getString("natpierce"));
        assertEquals(java.util.List.of(lan),ConnectionHistory.addresses(saved));
        assertFalse(NetworkSettings.shouldRestoreVpn("lan",""));
    }
    @Test public void pendingPeerSelectionCannotReplaceVerifiedTunnelOnLaunch() throws Exception {
        JSONObject saved=new JSONObject().put("target","connected").put("port",9443).put("shortId",true);
        JSONObject computer=new JSONObject().put("fingerprint","paired");
        assertSame(saved,NatPierceProfile.restoreTarget(saved,computer));
        NatPierceProfile.rememberTarget(saved,"paired");
        saved.put("target","pending").put("port",1111).put("targetPassword","another");
        JSONObject restored=NatPierceProfile.restoreTarget(saved,computer);
        assertEquals("connected",restored.getString("target"));
        assertEquals(9443,restored.getInt("port"));
        assertFalse(restored.has("targetPassword"));
        assertEquals("pending",saved.getString("target"));
        assertThrows(Exception.class,()->NatPierceProfile.restoreTarget(saved,computer.put("fingerprint","different")));
    }
    @Test public void shortNumberReassignmentFollowsVerifiedComputerNameAfterLogin() throws Exception {
        JSONObject config = new JSONObject().put("target", "1").put("targetName", "work").put("shortId", true);
        NatPierceProfile.rememberTarget(config, "original");
        config.put("target", "2").put("targetName", "other");
        JSONObject restored = NatPierceProfile.restoreTarget(config, new JSONObject().put("fingerprint", "original"));
        var rows = NatPierceProtocol.computers("1|other|2|work|");
        assertSame(rows.get(1), NatPierceProfile.listedTarget(restored, rows));
        assertSame(rows.get(0), NatPierceProfile.listedTarget(config, rows));
        NatPierceProfile.resolveShortTarget(restored, rows);
        assertEquals("2", restored.getString("target"));
        assertEquals("work", restored.getString("targetName"));
        assertEquals("1", config.getJSONObject("verifiedTarget").getString("target"));
        assertEquals("original", config.getJSONObject("verifiedTarget").getString("fingerprint"));
    }
    @Test public void missingOrAmbiguousNameDoesNotReuseAnotherComputersNumber() throws Exception {
        JSONObject config = new JSONObject().put("target", "1").put("targetName", "work").put("shortId", true);
        for (String list : new String[]{"", "1|other|", "1|work|2|work|"}) {
            var rows = NatPierceProtocol.computers(list);
            assertNull(NatPierceProfile.listedTarget(config, rows));
            assertThrows(Exception.class, () -> NatPierceProfile.resolveShortTarget(config, rows));
            assertEquals("1", config.getString("target"));
        }
        config.put("targetPassword", "private");
        assertThrows(Exception.class, () -> NatPierceProfile.resolveShortTarget(config, NatPierceProtocol.computers("2|work|")));
        assertEquals("1", config.getString("target"));
    }
    @Test public void manualCodesAndLongIdentifiersRemainLiteral() throws Exception {
        var rows = NatPierceProtocol.computers("1|work|2|other|12345678|renamed|");
        JSONObject config = new JSONObject().put("target", "2").put("targetName", "2").put("shortId", true);
        NatPierceProfile.resolveShortTarget(config, rows);
        assertSame(rows.get(1), NatPierceProfile.listedTarget(config, rows));
        config.put("target", "12345678").put("targetName", "work").put("shortId", false);
        NatPierceProfile.resolveShortTarget(config, rows);
        assertSame(rows.get(2), NatPierceProfile.listedTarget(config, rows));
        assertEquals("12345678", config.getString("target"));
    }
    @Test public void messageLinksUseOnlyTheirOwnFileReferencesDuringStreamingAndAfterCompletion() throws Exception {
        JSONObject file = new JSONObject().put("id","authorized").put("path","C:\\我的 目录\\app+15.apk");
        JSONObject message = new JSONObject().put("type","message").put("phase","final_answer")
            .put("text","[下载](</C:/我的 目录/app+15.apk>)").put("files",new JSONArray().put(file));
        JSONObject turn = new JSONObject().put("timeline",new JSONArray().put(message));
        JSONObject thread = new JSONObject().put("id","chat").put("turns",new JSONArray().put(turn));
        for (String status : new String[]{"inProgress","completed"}) {
            turn.put("status",status);
            JSONObject row=ChatRows.build(thread).get(0).data;
            JSONArray files=ChatRows.linkFiles(row);
            assertEquals("authorized",ChatRows.linkedFile(files,"/C:/我的 目录/app+15.apk").getString("id"));
            assertNotNull(ChatRows.linkedFile(files,"file:///c:/我的 目录/app+15.apk:12:2"));
            assertNull(ChatRows.linkedFile(files,"D:/我的 目录/app+15.apk"));
            assertNull(ChatRows.linkedFile(files,"//C:/我的 目录/app+15.apk"));
            assertNull(ChatRows.linkedFile(files,"javascript:alert(1)"));
            assertNull(ChatRows.linkedFile(new JSONArray(),"/C:/我的 目录/app+15.apk"));
        }
    }
    @Test public void enhancedApplicationIdMigratesTheActualConnectedNetwork()throws Exception{
        JSONObject connection=new JSONObject().put("address","https://10.6.22.1:9443").put("addresses",new JSONObject().put("lan","https://192.168.1.5:9443").put("natpierce","https://10.6.22.1:9443"));
        assertEquals("natpierce",NetworkSettings.restoredMode(connection,"lan","natpierce"));
        assertEquals("lan",NetworkSettings.restoredMode(connection.put("address","https://192.168.1.5:9443"),"lan","natpierce"));
        assertEquals("easytier",NetworkSettings.restoredMode(null,"easytier","natpierce"));
        assertEquals("lan",NetworkSettings.restoredMode(null,"unknown",""));
    }
    @Test public void returningFromNetworkSettingsReloadsAddressAndRotatedAuthorization()throws Exception{
        JSONObject saved=new JSONObject().put("address","https://10.6.22.1:9443").put("fingerprint","computer").put("token","new-token");
        assertFalse(ConnectionProfile.matches(saved,"https://192.168.1.5:9443","computer","new-token"));
        assertFalse(ConnectionProfile.matches(saved,"https://10.6.22.1:9443","computer","old-token"));
        assertTrue(ConnectionProfile.matches(saved,"https://10.6.22.1:9443","computer","new-token"));
        assertFalse(ConnectionProfile.matches(null,"https://10.6.22.1:9443","computer","new-token"));
    }
    @Test public void missingSavedChatCanRecoverWithoutTreatingValidPermissionErrorsAsDeletion()throws Exception{
        JSONArray catalog=new JSONArray().put(new JSONObject().put("id","available"));
        assertFalse(MobileState.catalogContains(catalog,"removed"));
        assertEquals("available",MobileState.replacementSelection(catalog,"removed"));
        assertTrue(MobileState.catalogContains(catalog,"available"));
        assertEquals("",MobileState.replacementSelection(new JSONArray(),"removed"));
    }
    @Test public void failureMessagesDistinguishAuthorizationCertificateAndTransport()throws Exception{
        assertTrue(ConnectionFailure.pairing(new RemoteApi.ApiException(409,"private")).contains("授权设备已满"));
        assertTrue(ConnectionFailure.pairing(new RemoteApi.ApiException(429,"private")).contains("一分钟"));
        assertFalse(ConnectionFailure.describe(new RemoteApi.ApiException(409,"private")).contains("授权设备已满"));
        assertTrue(ConnectionFailure.describe(new RemoteApi.ApiException(401,"sensitive server response")).contains("授权已失效"));
        assertTrue(ConnectionFailure.describe(new RemoteApi.ApiException(403,"sensitive server response")).contains("未允许访问"));
        assertTrue(ConnectionFailure.describe(new javax.net.ssl.SSLHandshakeException("private details")).contains("证书验证失败"));
        assertTrue(ConnectionFailure.describe(new java.net.SocketTimeoutException("private address")).contains("超时"));
        assertTrue(ConnectionFailure.describe(new java.net.ConnectException("private address")).contains("端口无法连接"));
        assertTrue(ConnectionFailure.describe(new java.net.NoRouteToHostException("private address")).contains("无法到达"));
    }
    @Test public void failureMessagesNeverIncludeRawServerOrCredentialDetails()throws Exception{
        for(Exception error:new Exception[]{new RemoteApi.ApiException(500,"Bearer secret"),new Exception("Bearer secret"),new Exception("private",new javax.net.ssl.SSLException("Bearer secret"))}){
            assertFalse(ConnectionFailure.describe(error).contains("secret"));assertFalse(ConnectionFailure.describe(error).contains("private"));
        }
        assertTrue(ConnectionFailure.describe(new Exception("outer",new javax.net.ssl.SSLException("inner"))).contains("证书"));
    }
    @Test public void uploadDiagnosticsKeepOnlySafeTargetAndTransferFacts() throws Exception {
        RemoteApi.UploadTrace trace = new RemoteApi.UploadTrace("https://192.168.101.1:9443", 2048);
        trace.next(RemoteApi.UploadTrace.Stage.CONNECT);
        trace.sent = 1024;
        trace.status = 403;
        String summary = trace.summary();
        assertTrue(summary.contains("192.168.101.1:9443"));
        assertTrue(summary.contains("1024 / 2048 字节"));
        assertTrue(summary.contains("HTTP 403"));
        assertFalse(summary.contains("threadId"));
        assertFalse(summary.contains("token"));
        assertFalse(summary.contains("/v1/"));
    }
    @Test public void structuredConnectionPhasesAndVpnReadinessDoNotDependOnDisplayCopy() throws Exception {
        JSONObject online = new JSONObject().put("online", true);
        JSONObject thread = new JSONObject().put("ready", true);
        assertEquals("error", UsagePresentation.connection(new JSONObject(), thread, SessionService.ConnectionPhase.ERROR));
        assertEquals("offline", UsagePresentation.connection(new JSONObject(), thread, SessionService.ConnectionPhase.IDLE));
        assertEquals("connected", UsagePresentation.connection(online, thread, SessionService.ConnectionPhase.CONNECTED));
        EasyTierVpnService.running = true;
        EasyTierVpnService.status = EasyTierVpnService.Status.CONNECTING;
        assertFalse(EasyTierVpnService.isReady());
        EasyTierVpnService.status = EasyTierVpnService.Status.CONNECTED;
        assertTrue(EasyTierVpnService.isReady());
        EasyTierVpnService.running = false;
        assertFalse(EasyTierVpnService.isReady());
        EasyTierVpnService.status = EasyTierVpnService.Status.DISCONNECTED;
    }
    @Test public void messageBodyRoutesTildeCodeFencesToRichRenderer() {
        assertTrue(MessageBody.needsRich("~~~\nplain code\n~~~"));
        assertFalse(MessageBody.needsRich("普通纯文本消息"));
    }
}
