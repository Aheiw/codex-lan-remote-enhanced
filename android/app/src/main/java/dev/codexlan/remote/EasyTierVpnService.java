package dev.codexlan.remote;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.VpnService;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import com.easytier.jni.EasyTierJNI;
import org.json.JSONObject;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public final class EasyTierVpnService extends VpnService {
    public enum Status { DISCONNECTED, CONNECTING, CONNECTED, ERROR }
    public static volatile Status status = Status.DISCONNECTED;
    public static volatile String state = "未连接";
    public static volatile boolean running;
    public static boolean isReady() { return running && status == Status.CONNECTED; }
    static boolean releasing() {
        EasyTierVpnService current = instance;
        return current != null && current.stopping && !current.cleanupComplete;
    }
    private static volatile EasyTierVpnService instance;
    private ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private ParcelFileDescriptor tun;
    private boolean nativeStarted;
    private volatile boolean stopping;
    private volatile boolean cleanupComplete;
    private EasyTierProfile profile;
    private String computerHost;
    private volatile EasyTierProfile assignedProfile;
    private static volatile long interfaceVersion;
    private static volatile long interfaceReadyAt;
    static long interfaceAgeMs() { return android.os.SystemClock.elapsedRealtime() - interfaceReadyAt; }
    static long interfaceVersion() { return interfaceVersion; }
    static boolean ownsAddress(String address) {
        EasyTierVpnService service = instance;
        try {
            return isReady() && service != null && service.assignedProfile != null && service.assignedProfile.containsComputer(address);
        } catch (Exception invalid) { return false; }
    }
    private static final long ADDRESS_TIMEOUT_MS = 60_000;
    private long startedAt;
    private String notifiedState = "";
    private String tunCidr = "";

    @Override public void onCreate(){super.onCreate();instance=this;}

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || "stop".equals(intent.getAction())) {
            if (intent != null) NetworkSettings.pauseVpn(this, "easytier");
            stopNetwork(Status.DISCONNECTED, "已断开"); return START_NOT_STICKY;
        }
        boolean smart = SmartRouteController.ACTION_START.equals(intent.getAction());
        boolean restore = "restore".equals(intent.getAction());
        if (smart && !SmartRouteController.allowStart(this, intent)) {
            if (!running) stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (restore && (!NetworkSettings.canRestore(this,"easytier") || PairingCoordinator.busy()
                || NatPierceVpnService.running || NatPierceVpnService.releasing()
                || !NetworkSettings.availableForVpn(this, true, false))) {
            if (!running) stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (!smart && !restore) NetworkSettings.resumeVpn(this, "easytier");
        if(stopping){
            if(!cleanupComplete)return START_NOT_STICKY;
            // The system may retain its VPN binding after disconnection.
            worker=Executors.newSingleThreadScheduledExecutor();stopping=false;cleanupComplete=false;
        }
        if (running) return START_NOT_STICKY;
        if (!smart && !restore) {
            NetworkSettings.pauseVpn(this,"natpierce");
            NatPierceVpnService.disconnect(this);
        }
        running = true; status = Status.CONNECTING; state = "正在启动 EasyTier…";
        NotificationManager notifications = getSystemService(NotificationManager.class);
        NotificationChannel channel = new NotificationChannel("easytier", "EasyTier 运行提示（可关闭）", NotificationManager.IMPORTANCE_LOW);
        channel.setShowBadge(false); channel.setSound(null, null); channel.enableVibration(false);
        notifications.createNotificationChannel(channel);
        if (Build.VERSION.SDK_INT >= 34) startForeground(7, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        else startForeground(7, notification());
        worker.execute(() -> {
            try {
                JSONObject saved = new SecureSession(this, "easytier").load();
                if (saved == null) throw new Exception();
                boolean dhcp = saved.optBoolean("dhcp");
                profile = new EasyTierProfile(saved.getString("name"), saved.optString("secret"), saved.getString(dhcp?"networkCidr":"cidr"), EasyTierProfile.updatedPeers(saved.getString("peers")),dhcp,saved.optBoolean("kcpProxy",true));
                computerHost = new java.net.URI(NetworkSettings.easyTierTarget(saved, "")).getHost();
                if (stopping) return;
                // Never log config or native error strings: they may contain network credentials.
                if (EasyTierJNI.INSTANCE.parseConfig(profile.toml()) != 0 || EasyTierJNI.INSTANCE.runNetworkInstance(profile.toml()) != 0) throw new Exception();
                nativeStarted = true; startedAt = android.os.SystemClock.elapsedRealtime(); status = Status.CONNECTING; state = "正在等待虚拟网络…";
                checkNetwork();
            } catch (Throwable error) { stopNetwork(Status.ERROR, "EasyTier 启动失败，请检查配置和原生库兼容性"); }
        });
        return START_NOT_STICKY;
    }
    private Notification notification() {
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, EasyTierVpnService.class).setAction("stop"), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, "easytier").setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle("Codex LAN · EasyTier").setContentText(state).setContentIntent(open)
            .setOngoing(false).setOnlyAlertOnce(true).setShowWhen(false)
            .addAction(new Notification.Action.Builder(null, "断开组网", stop).build()).build();
    }
    private void checkNetwork() {
        monitor();
        if (!stopping) {
            // Poll quickly only while the native interface is being created.
            try {
                worker.schedule(this::checkNetwork, isReady() ? 3000 : 250, TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.RejectedExecutionException stopped) {
                if (!stopping) throw stopped;
            }
        }
    }
    static String waitingForAddress(String message, long elapsed) {
        if (elapsed < 1000) return message + "…";
        return message + " · 已等待 " + elapsed / 1000 + " 秒"
            + (elapsed >= 10000 ? "，请检查电脑端手机连接服务是否运行" : "");
    }
    private void monitor() {
        if (stopping) return;
        String stage = "读取网络状态";
        try {
            JSONObject map = new JSONObject(EasyTierJNI.INSTANCE.collectNetworkInfos()).optJSONObject("map");
            JSONObject instance = map == null ? null : map.optJSONObject(EasyTierProfile.INSTANCE);
            long elapsed = android.os.SystemClock.elapsedRealtime() - startedAt;
            if (instance == null || !instance.optBoolean("running")) {
                if (elapsed > 30000) { stopNetwork(Status.ERROR, "EasyTier 实例未就绪，请检查配置"); }
                return;
            }
            JSONObject node = instance.optJSONObject("my_node_info");
            JSONObject address = node == null ? null : node.optJSONObject("virtual_ipv4");
            if (address == null) {
                status = Status.CONNECTING;
                state = waitingForAddress(profile.dhcp ? "正在自动分配虚拟 IP" : "正在等待虚拟地址", elapsed);
                if (elapsed >= ADDRESS_TIMEOUT_MS) stopNetwork(Status.ERROR, "未获得虚拟地址，请检查电脑端手机连接服务和组网节点");
                return;
            }
            stage = "校验虚拟地址";
            EasyTierProfile assigned = profile.assigned(address, computerHost, tun == null ? ADDRESS_TIMEOUT_MS - elapsed : 0);
            if (assigned == null) {
                status = Status.CONNECTING;
                state = waitingForAddress("正在等待 EasyTier 分配 " + profile.subnet + "/" + profile.prefix + " 内的可用地址", elapsed);
                return;
            }
            String cidr=assigned.address+"/"+assigned.prefix;
            boolean changed = tun == null || !cidr.equals(tunCidr) || status != Status.CONNECTED;
            if (tun == null || !cidr.equals(tunCidr)) {
                stage = "创建 VPN 接口";
                Builder builder = new Builder().setSession("Codex LAN EasyTier").setMtu(1380).setBlocking(false)
                    .addAddress(assigned.address, assigned.prefix).addRoute(assigned.subnet, assigned.prefix);
                if (Build.VERSION.SDK_INT >= 29) builder.setMetered(false);
                ParcelFileDescriptor previous=tun;
                tun = builder.establish(); if (tun == null) {tun=previous;throw new Exception();}
                // EasyTier borrows this FD (close_fd_on_drop=false). Java owns it.
                // A detached duplicate would survive both native shutdown and tun.close().
                stage = "绑定 EasyTier 接口";
                try { if (EasyTierJNI.INSTANCE.setTunFd(EasyTierProfile.INSTANCE, tun.getFd()) != 0) throw new Exception(); }
                finally { if(previous!=null)previous.close(); }
                tunCidr=cidr;
            }
            int peers = instance.optJSONArray("routes") == null ? 0 : instance.optJSONArray("routes").length();
            if (stopping) return;
            assignedProfile = assigned;
            if (changed) {
                interfaceReadyAt = android.os.SystemClock.elapsedRealtime();
                interfaceVersion++;
            }
            status = Status.CONNECTED;
            state = "虚拟接口 " + cidr + (profile.dhcp?" · DHCP":"") + " · 路由节点 " + peers;
            if (changed) SessionService.easyTierReady();
            if (!state.equals(notifiedState)) {
                notifiedState = state;
                getSystemService(NotificationManager.class).notify(7, notification());
            }
        } catch (Throwable error) {
            String detail = error.getMessage();
            if (detail == null || !(detail.startsWith("分配地址") || detail.startsWith("虚拟地址字段")
                    || detail.startsWith("虚拟地址格式") || detail.startsWith("IPv4 地址"))) {
                detail = error.getClass().getSimpleName();
            }
            stopNetwork(Status.ERROR, stage + "失败：" + detail);
        }
    }
    public static void disconnect(android.content.Context context){
        EasyTierVpnService service=instance;
        if(service!=null)service.stopNetwork(Status.DISCONNECTED, "已断开");
        else context.stopService(new Intent(context,EasyTierVpnService.class));
    }
    private synchronized void stopNetwork(Status nextStatus, String finalState){
        if(stopping)return;
        stopping=true;
        state=finalState;
        status=nextStatus;
        running=false;
        // Android binds active VPN services. Release the native-owned duplicate
        // and our TUN before stopSelf, otherwise onDestroy may never be called.
        worker.execute(()->{
            try{if(nativeStarted)EasyTierJNI.INSTANCE.retainNetworkInstance(null);}catch(Throwable ignored){}
            try{if(tun!=null)tun.close();}catch(Exception ignored){}
            tun=null;tunCidr="";nativeStarted=false;status=nextStatus;state=finalState;
            new android.os.Handler(getMainLooper()).post(()->{stopForeground(STOP_FOREGROUND_REMOVE);cleanupComplete=true;stopSelf();});
        });
        worker.shutdown();
    }
    @Override public void onRevoke(){
        Diagnostics.recordEvent("easytier.vpn_revoked");
        stopNetwork(Status.ERROR, "VPN 授权已撤销");
        SessionService.vpnInterrupted("easytier");
    }
    @Override public void onDestroy(){
        if (status == Status.CONNECTED || status == Status.CONNECTING) stopNetwork(Status.DISCONNECTED, "已断开");
        else stopNetwork(status, state);
        if(instance==this)instance=null;
        super.onDestroy();
    }
}
