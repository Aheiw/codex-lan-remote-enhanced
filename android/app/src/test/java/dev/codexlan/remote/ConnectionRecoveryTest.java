package dev.codexlan.remote;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class ConnectionRecoveryTest {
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
