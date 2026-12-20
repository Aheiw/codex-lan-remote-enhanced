package dev.codexlan.remote;

import org.json.JSONObject;

/** Wait for a verified peer; never automatically replay a pairing POST. */
final class PairingHandshake {
    // Only a newly issued, unsaved pairing belongs to this attempt.
    static final class Pending implements AutoCloseable {
        private Runnable release;

        Pending(Runnable release) { this.release = release; }

        static Pending issued(RemoteApi candidate, JSONObject result) throws Exception {
            if (candidate.token != null) throw new IllegalStateException("请保留已有配对");
            if (!(result.opt("token") instanceof String token) || token.isEmpty()) throw new Exception("电脑未返回有效配对凭据");
            candidate.token = token;
            RemoteApi cleanup = candidate.readChannel();
            return new Pending(() -> {
                // The VPN worker can be interrupted or cancelled during verification.
                java.util.concurrent.CompletableFuture.runAsync(() -> {
                    try { cleanup.call("DELETE", "/v1/session", null, null, 3000, 3000); }
                    catch (Exception ignored) { /* Best effort when the network has gone away. */ }
                    finally { cleanup.cancel(); }
                });
            });
        }

        void saved() { release = null; }

        @Override public void close() {
            Runnable action = release;
            release = null;
            if (action != null) action.run();
        }
    }

    interface Transport { JSONObject call(String method,String path,JSONObject body) throws Exception; }
    interface Clock { long now(); }
    interface Pause { void sleep(long millis) throws Exception; }
    interface BeforeSubmit { void run() throws Exception; }
    static JSONObject run(Transport transport,JSONObject body,Clock clock,Pause pause,BeforeSubmit beforeSubmit) throws Exception {
        long deadline=clock.now()+30000;int attempts=0;
        while(true){
            try {
                JSONObject info=transport.call("GET","/v1/info",null);
                if(info.optInt("protocol")!=1)throw new Exception("电脑协议不兼容，请更新电脑插件");
                if(!info.optBoolean("pairingOpen"))throw new Exception("电脑配对码已过期，请生成新码后重新扫描");
                break;
            }catch(java.io.IOException error){
                if(error instanceof javax.net.ssl.SSLException)throw new Exception("电脑证书验证失败，请重新扫描电脑配对码");
                if(clock.now()>=deadline)throw new Exception("已加入组网，但暂时无法连接电脑；请确认电脑连接服务和虚拟 IP");
                pause.sleep(Math.min(1000,250L*(++attempts)));
            }
        }
        beforeSubmit.run();
        try{return transport.call("POST","/v1/pair",body);}
        catch(java.io.IOException error){throw new Exception("配对结果未确认，请重新扫描配对码；不会自动重复提交");}
    }
}
