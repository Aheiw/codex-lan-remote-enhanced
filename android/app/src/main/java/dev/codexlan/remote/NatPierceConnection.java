package dev.codexlan.remote;

import android.content.Context;
import android.content.Intent;
import org.json.JSONObject;
import java.net.SocketTimeoutException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Connects to the selected tunnel peer, preserving the existing computer certificate. */
final class NatPierceConnection {
    private volatile RemoteApi candidate;

    void cancel() {
        RemoteApi current = candidate;
        if (current != null) current.cancel();
    }

    private static int remainingMs(long deadline) throws SocketTimeoutException {
        long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
        if (remaining <= 0) throw new SocketTimeoutException();
        return (int)remaining;
    }

    private JSONObject verify(String address, JSONObject before, BooleanSupplier active,
                              Consumer<String> progress) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
        int attempt = 0;
        while (active.getAsBoolean()) {
            try {
                int remaining = remainingMs(deadline);
                if (++attempt > 1) progress.accept("正在重试电脑聊天服务（第 " + attempt + " 次）…");
                candidate = before == null
                    ? LanDiscovery.candidate(address, Math.min(3000, remaining))
                    : new RemoteApi(address, before.getString("fingerprint"), before.getString("token"));
                if (!active.getAsBoolean()) return null;
                // The sync worker will fetch history after selecting a chat. Never reset its delta baseline here.
                if (before == null) return candidate.probe("/v1/info", remainingMs(deadline));
                return verifySession(deadline,active);
            } catch (Exception failure) {
                cancel();
                candidate = null;
                if (!active.getAsBoolean()) return null;
                if (!ReconnectPolicy.transportFailed(failure) || System.nanoTime() >= deadline) {
                    throw new Exception(ConnectionFailure.describe(failure), failure);
                }
                Thread.sleep(400);
            }
        }
        return null;
    }

    private JSONObject verifySession(long deadline, BooleanSupplier active) throws Exception {
        return DirectConnection.verifySession((path, timeout) -> {
            if (!active.getAsBoolean()) throw new java.io.InterruptedIOException();
            return candidate.probe(path, Math.min(timeout,remainingMs(deadline)));
        });
    }

    boolean connect(Context context,String server,int port,JSONObject config,boolean restoring,BooleanSupplier active,
                    Consumer<String> progress)throws Exception{
        if(!LanDiscovery.privateIp(server))throw new Exception("电脑未返回局域网虚拟地址，请检查皎月连组网模式");
        String address=MobileState.connectionAddress(server+":"+port);
        SecureSession storage=new SecureSession(context);JSONObject before=storage.load();
        if (restoring && before == null) throw new Exception("请先连接已配对的电脑");
        if(PairingCoordinator.busy())throw new Exception("请先完成或取消当前扫码配对，再连接皎月连");
        PairingHandshake.Pending pending=null;
        try{
            JSONObject info = verify(address, before, active, progress);
            if (info == null || !active.getAsBoolean()) return false;
            if(before==null){
                if(!info.optBoolean("lanNoPair"))throw new Exception("皎月连已接通。请在电脑插件开启“组网免扫码连接”，或返回连接引导扫码配对。");
                if(!active.getAsBoolean())return false;
                progress.accept("电脑已响应，正在获取连接授权…");
                // Never automatically retry this credential-creating request.
                try {
                    JSONObject issued = candidate.call("POST", "/v1/lan-connect", new JSONObject().put("name", android.os.Build.MODEL), null, 3000, 8000);
                    pending = PairingHandshake.Pending.issued(candidate, issued);
                    if (!active.getAsBoolean()) return false;
                    verifySession(System.nanoTime()+TimeUnit.SECONDS.toNanos(8),active);
                } catch (Exception failure) {
                    throw new Exception(pending==null ? ConnectionFailure.pairing(failure) : ConnectionFailure.describe(failure), failure);
                }
            }
            if(!active.getAsBoolean())return false;
            synchronized (NetworkSettings.class) {
                JSONObject current=storage.load();
                if(!NatPierceProfile.unchanged(before,current))
                    throw new Exception("电脑连接已在其他页面修改，请重新点击连接");
                if(!active.getAsBoolean())return false;
                if(current==null)current=new JSONObject().put("fingerprint",candidate.fingerprint).put("token",candidate.token);
                String previous=NetworkSettings.preferences(context).getString("networkMode","lan");
                new SecureSession(context,"natpierce").save(NatPierceProfile.rememberTarget(config, candidate.fingerprint));
                storage.save(NetworkSettings.verifiedProfile(current,previous,"natpierce",candidate.address));
                if(pending!=null)pending.saved();
                NetworkSettings.preferences(context).edit().putString("networkMode","natpierce").commit();
            }
            if (!restoring) PairingCoordinator.discard(context);
            context.startForegroundService(new Intent(context,SessionService.class).setAction("switch-address")
                .putExtra("networkMode","natpierce").putExtra("automatic",restoring));
            context.sendBroadcast(new Intent(SessionService.UPDATE).setPackage(context.getPackageName()));
            return true;
        }finally{
            if(pending!=null)pending.close();
            cancel();candidate=null;
        }
    }
}
