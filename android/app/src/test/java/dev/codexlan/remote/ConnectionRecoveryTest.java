package dev.codexlan.remote;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class ConnectionRecoveryTest {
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
