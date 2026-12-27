package dev.codexlan.remote;

import android.app.*;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.VpnService;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import org.json.JSONObject;
import java.net.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Owns only the VPN created by this app. External VPN apps are never controlled. */
public final class NatPierceVpnService extends VpnService {
    static final String UPDATE="dev.codexlan.remote.NATPIERCE_CHANGED";
    static volatile String state="未连接";
    static volatile boolean running,ready,connecting;
    private volatile boolean verified;
    private final NatPierceConnection verification = new NatPierceConnection();
    private volatile boolean restoring, cleanupComplete;
    private static volatile String peerAddress="";
    private static volatile NatPierceVpnService instance;
    private final AtomicBoolean stopping=new AtomicBoolean();
    private ExecutorService io=Executors.newFixedThreadPool(3);
    private volatile ParcelFileDescriptor tun;
    private volatile DatagramSocket socket;
    private volatile JSONObject activeConfig;
    private volatile String clientAddress="";
    private NatPierceCore core;
    private byte[] key,hello,bye;
    private int startId;
    private boolean started;
    private volatile boolean tunnelConfirmed;
    private int peerPort;
    private volatile String peerName="";
    private final AtomicBoolean checkingChat=new AtomicBoolean();
    private final AtomicBoolean reconnecting=new AtomicBoolean();

    static void connect(Context context) {
        NetworkSettings.pauseVpn(context, "easytier");
        if (EasyTierVpnService.running) EasyTierVpnService.disconnect(context);
        context.startForegroundService(new Intent(context, NatPierceVpnService.class).setAction("connect"));
    }

    @Override public void onCreate(){super.onCreate();instance=this;}
    @Override public int onStartCommand(Intent intent,int flags,int id){
        startId=id;
        if(intent==null||"stop".equals(intent.getAction())){
            if(intent!=null)NetworkSettings.pauseVpn(this,"natpierce");
            stopNetwork("已断开");return START_NOT_STICKY;
        }
        boolean auto = "restore".equals(intent.getAction());
        if (auto && (!NetworkSettings.canRestore(this,"natpierce") || PairingCoordinator.busy()
                || EasyTierVpnService.running || EasyTierVpnService.releasing()
                || !NetworkSettings.availableForVpn(this, true, false))) {
            if (!started) stopSelf(id);
            return START_NOT_STICKY;
        }
        if (!auto) NetworkSettings.resumeVpn(this, "natpierce");
        if (stopping.get()) {
            if (!cleanupComplete) return START_NOT_STICKY;
            // Android can retain a bound VPN service even after stopSelf().
            io=Executors.newFixedThreadPool(3);
            core=null; tun=null; socket=null; activeConfig=null;
            key=hello=bye=null; peerPort=0; tunnelConfirmed=false;
            cleanupComplete=false; started=false; instance=this;
            stopping.set(false);
        }
        if(started){if(!auto && !ready && !connecting && !verified)connectChat();return START_NOT_STICKY;}
        restoring=auto;started=true;running=true;ready=false;connecting=true;verified=false;peerName="";state="正在启动皎月连…";
        NotificationChannel channel=new NotificationChannel("natpierce","皎月连连接状态",NotificationManager.IMPORTANCE_LOW);
        channel.setSound(null,null);channel.setShowBadge(false);getSystemService(NotificationManager.class).createNotificationChannel(channel);
        if(Build.VERSION.SDK_INT>=34)startForeground(9,notification(),ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);else startForeground(9,notification());
        changed();
        NatPierceCore.WORK.execute(()->{
            try{
                JSONObject config=new SecureSession(this,"natpierce").load();
                if (restoring) config = NatPierceProfile.restoreTarget(config, new SecureSession(this).load());
                if(config==null||config.optString("target").trim().isEmpty())throw new Exception("请先登录皎月连并选择电脑");
                activeConfig=config;
                peerName=config.optString("targetName",config.optString("target"));
                core=NatPierceCore.load(this,this::status);
                if(stopping.get())return;
                status("正在登录皎月连…");core.login(this,config,true);
                if(stopping.get())return;
                TunnelParams params=punchTunnel(config);
                if(stopping.get())return;
                // Disconnect only our own EasyTier instance, after Android VPN approval.
                EasyTierVpnService.disconnect(this);
                establish(params);
                if(stopping.get())return;
                int port=config.optInt("port",9443);if(port<1024||port>65535)throw new Exception("电脑插件端口应为 1024–65535");
                peerPort=port;
                io.execute(this::sendPackets);io.execute(this::receivePackets);
                connectChat();
            }catch(Exception failure){stopNetwork(safe(failure));}
            catch(Throwable failure){stopNetwork("皎月连内核无法运行，请重启应用或使用外部皎月连");}
        });
        return START_NOT_STICKY;
    }

    private static final class TunnelParams {
        final String client,server,cidr;
        final int localPort;
        final byte[] key,hello,bye;
        final InetSocketAddress endpoint;
        TunnelParams(String client,String server,String cidr,int localPort,byte[] key,byte[] hello,byte[] bye,InetSocketAddress endpoint){
            this.client=client;this.server=server;this.cidr=cidr;this.localPort=localPort;
            this.key=key;this.hello=hello;this.bye=bye;this.endpoint=endpoint;
        }
    }

    private TunnelParams punchTunnel(JSONObject config)throws Exception{
        Exception lastError=null;
        for(int attempt=0;attempt<2&&!stopping.get();attempt++){
            try{
                status(attempt==0?"正在连接所选电脑…":"正在重试皎月连打洞…");
                core.close();
                if(attempt>0){Thread.sleep(400);core.login(this,config,true);}
                if (NatPierceProfile.namedShortTarget(config)) {
                    NatPierceProfile.resolveShortTarget(config, NatPierceProtocol.computers(core.text("pClist")));
                }
                if (stopping.get()) break;
                core.prepareNetwork(this);
                Diagnostics.recordEvent("natpierce_punch_start");
                core.penetrate(config.getString("target"),config.optString("targetPassword"),config.optBoolean("shortId"));
                String client=core.text("getVpnClientIP"),server=core.text("getVpnServerIP");
                if(client==null||client.trim().isEmpty())throw new Exception("电脑皎月连当前为端口映射模式。请在电脑端开启虚拟组网后重试。");
                NatPierceProtocol.ipv4(client);NatPierceProtocol.ipv4(server);
                if(!LanDiscovery.privateIp(server)||client.equals(server))throw new Exception("皎月连返回的虚拟地址无效");
                long localPort=core.localPort();if(localPort<0||localPort>65535)throw new Exception("皎月连本地端口无效");
                byte[] xorKey=core.xorKey();
                byte[] hi=NatPierceProtocol.control(true,client,server,xorKey);
                byte[] lo=NatPierceProtocol.control(false,client,server,xorKey);
                InetSocketAddress endpoint=NatPierceProtocol.endpoint(core.text("getHoleAddr"));
                Diagnostics.recordEvent("natpierce_punch_endpoint_ready");
                return new TunnelParams(client,server,core.serverCidr(),(int)localPort,xorKey,hi,lo,endpoint);
            }catch(Exception failure){
                Diagnostics.recordEvent("natpierce_punch_failed");
                lastError=failure;
            }
        }
        throw lastError!=null?lastError:new Exception("皎月连打洞失败");
    }

    private synchronized void connectChat(){
        if(stopping.get()||tun==null||peerPort==0||!checkingChat.compareAndSet(false,true))return;
        verified=false;
        connecting=true;
        status(tunnelConfirmed ? verificationStatus() : "正在等待所选电脑回应…");
        io.execute(()->{
            try{
                boolean connected = verification.connect(this,peerAddress,peerPort,activeConfig,restoring,
                    () -> !stopping.get() && !PairingCoordinator.busy() && (!restoring || NetworkSettings.canRestore(this,"natpierce")),
                    this::status);
                if (stopping.get()) return;
                if (!connected) {
                    stopNetwork("连接已取消，请检查当前配对状态");
                    return;
                }
                verified=true;
                if (!ready) status("电脑验证通过，正在同步会话…");
            }catch(Exception unavailable){
                if(!stopping.get()&&!ready){
                    if (ReconnectPolicy.transportFailed(unavailable)) {
                        String reason = tunnelConfirmed
                            ? "皎月连已接通，但「" + peerName + "」的聊天服务未响应。请确认选中了运行 Codex LAN 的电脑，端口为 " + peerPort
                            : "所选电脑未响应，请确认皎月连在线后重试";
                        stopNetwork(reason);
                    } else {
                        status(safe(unavailable));
                    }
                }
            } finally {
                checkingChat.set(false);
                if(!stopping.get() && instance==this){connecting=false;changed();}
            }
        });
    }

    private String verificationStatus() {
        return "组网在线，正在验证「" + peerName + "」的聊天服务（端口 " + peerPort + "）…";
    }

    private synchronized void establish(TunnelParams params)throws Exception{
        if(stopping.get())return;
        DatagramSocket transport=createTransport(params.localPort,params.endpoint);
        try{
            Builder builder=new Builder().setSession("Codex LAN 皎月连").setMtu(1430).setBlocking(false)
                .addAddress(params.client,24);
            NatPierceProtocol.Cidr cidr=NatPierceProtocol.cidr(params.cidr);
            if(cidr!=null)builder.addRoute(cidr.address,cidr.prefix);
            else builder.addRoute(params.server,32);
            // Route only the selected computer/subnet. Keep the phone's DNS/default route intact.
            if(Build.VERSION.SDK_INT>=29)builder.setMetered(false);
            ParcelFileDescriptor descriptor=builder.establish();if(descriptor==null)throw new Exception("未授予 VPN 权限，请返回皎月连页面重连");
            key=params.key;hello=params.hello;bye=params.bye;
            tun=descriptor;socket=transport;peerAddress=params.server;clientAddress=params.client;
            transport.send(new DatagramPacket(hello,hello.length));
        }catch(Exception failure){transport.close();throw failure;}
    }

    private DatagramSocket createTransport(int localPort,InetSocketAddress endpoint)throws Exception{
        DatagramSocket transport=new DatagramSocket(null);
        try{
            if(!protect(transport))throw new Exception("无法保护组网传输套接字");
            transport.setReuseAddress(true);
            transport.bind(new InetSocketAddress(localPort));
            transport.connect(endpoint);
            transport.setSoTimeout(2000);
            return transport;
        }catch(Exception failure){transport.close();throw failure;}
    }

    private boolean repunchSocket(){
        JSONObject config=activeConfig;
        if(stopping.get()||core==null||config==null||!reconnecting.compareAndSet(false,true))return false;
        try{
            status("组网空闲或网络切换，正在重连隧道…");
            DatagramSocket old=socket;
            if(old!=null){old.close();}
            Future<Boolean> task=NatPierceCore.WORK.submit(()->{
                if(stopping.get())return false;
                core.close();
                core.login(this,config,true);
                TunnelParams params=punchTunnel(config);
                if(stopping.get())return false;
                if(!params.client.equals(clientAddress)||!params.server.equals(peerAddress)){
                    // Both packet loops hold the original TUN descriptor. A new address needs a fresh service.
                    return false;
                }else{
                    DatagramSocket next=createTransport(params.localPort,params.endpoint);
                    key=params.key;hello=params.hello;bye=params.bye;
                    socket=next;
                    next.send(new DatagramPacket(hello,hello.length));
                }
                return true;
            });
            return task.get(25,TimeUnit.SECONDS);
        }catch(Exception failure){
            return false;
        }finally{
            reconnecting.set(false);
        }
    }

    private void sendPackets(){
        byte[] packet=new byte[65535];ParcelFileDescriptor descriptor=tun;
        try{
            while(!stopping.get()){
                DatagramSocket transport=socket;
                if(transport==null||transport.isClosed()){Thread.sleep(50);continue;}
                int length;
                try{length=Os.read(descriptor.getFileDescriptor(),packet,0,packet.length);}
                catch(ErrnoException e){if(e.errno==OsConstants.EAGAIN||e.errno==OsConstants.EINTR){Thread.sleep(12);continue;}throw e;}
                if(length<=0){Thread.sleep(12);continue;}
                NatPierceProtocol.xor(packet,length,key);
                try{transport.send(new DatagramPacket(packet,length));}
                catch(Exception ignored){if(!reconnecting.get())throw ignored;}
            }
        }catch(Exception failure){if(!stopping.get())stopNetwork("皎月连隧道中断，请点击重新连接");}
    }

    private void receivePackets(){
        byte[] bytes=new byte[65535];ParcelFileDescriptor descriptor=tun;int timeouts=0;int repunches=0;
        try{
            while(!stopping.get()){
                DatagramSocket transport=socket;
                if(transport==null||transport.isClosed()){Thread.sleep(50);continue;}
                DatagramPacket packet=new DatagramPacket(bytes,bytes.length);
                try{transport.receive(packet);timeouts=0;repunches=0;}
                catch(SocketTimeoutException timeout){
                    if(++timeouts>=2&&timeouts%2==0){
                        try{transport.send(new DatagramPacket(hello,hello.length));}catch(Exception ignored){}
                    }
                    if(timeouts>=15){
                        timeouts=0;
                        if(++repunches>2||!repunchSocket())throw new Exception();
                    }
                    continue;
                }catch(SocketException closed){
                    if(reconnecting.get()&&!stopping.get()){Thread.sleep(100);continue;}
                    throw closed;
                }
                int length=packet.getLength();NatPierceProtocol.xor(bytes,length,key);
                int kind=NatPierceProtocol.kind(bytes,length);
                if(kind==1){stopNetwork("电脑已断开皎月连，请点击重新连接");return;}
                if(kind>=0&&!tunnelConfirmed){
                    tunnelConfirmed=true;
                    if(checkingChat.get() && !verified) status(verificationStatus());
                }
                if(kind!=2)continue;
                // A TUN write is one complete packet; never split a short write into new packets.
                while(!stopping.get()){
                    try{if(Os.write(descriptor.getFileDescriptor(),bytes,0,length)!=length)throw new Exception();break;}
                    catch(ErrnoException e){if(e.errno==OsConstants.EAGAIN||e.errno==OsConstants.EINTR){Thread.sleep(8);continue;}throw e;}
                }
            }
        }catch(Exception failure){if(!stopping.get())stopNetwork("皎月连连接超时或隧道中断，请重新连接");}
    }

    static void disconnect(Context context){NatPierceVpnService service=instance;if(service!=null)service.stopNetwork("已断开");else context.stopService(new Intent(context,NatPierceVpnService.class));}
    static boolean releasing(){NatPierceVpnService service=instance;return service!=null && service.stopping.get() && !service.cleanupComplete;}
    static boolean isRestoring(){NatPierceVpnService service=instance;return service!=null && service.restoring && !service.stopping.get();}
    static String currentTargetName() {
        NatPierceVpnService service = instance;
        return service == null || service.stopping.get() ? "" : service.peerName;
    }
    static boolean verifiedAddress(String address) {
        NatPierceVpnService service = instance;
        return service != null && service.verified && !service.stopping.get() && ownsAddress(address);
    }
    static boolean waitingForSync() {
        NatPierceVpnService service = instance;
        return service != null && service.verified && !ready && !service.stopping.get();
    }
    static boolean ownsAddress(String address){try{return running&&!peerAddress.isEmpty()&&peerAddress.equals(new java.net.URI(address).getHost());}catch(Exception invalid){return false;}}
    static void computerConnected(String address){NatPierceVpnService service=instance;if(service!=null&&!service.stopping.get()&&ownsAddress(address)){service.verified=true;ready=false;service.status("电脑验证通过，正在同步会话…");}}
    static void syncState(String address,boolean online,String reason){
        NatPierceVpnService service=instance;
        if(service==null||!verifiedAddress(address))return;
        boolean changed=ready!=online;ready=online;
        String next=online?"会话同步已连接 · "+service.peerName:"组网连接保留；"+reason;
        if(changed||!next.equals(state))service.status(next);
    }
    private synchronized void stopNetwork(String reason){
        if(!stopping.compareAndSet(false,true))return;
        ready=false;connecting=false;verified=false;peerAddress="";clientAddress="";state=reason;
        try{if(socket!=null&&!socket.isClosed()&&bye!=null)socket.send(new DatagramPacket(bye,bye.length));}catch(Exception ignored){}
        if(socket!=null)socket.close();try{if(tun!=null)tun.close();}catch(Exception ignored){}io.shutdownNow();
        changed();
        NatPierceCore.WORK.execute(()->{
            verification.cancel();
            if(core!=null)core.close();if(key!=null)java.util.Arrays.fill(key,(byte)0);
            try {
                while (!io.awaitTermination(1, TimeUnit.SECONDS)) io.shutdownNow();
            } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            new android.os.Handler(getMainLooper()).post(()->{
                if(instance==this){
                    stopForeground(STOP_FOREGROUND_REMOVE);
                    cleanupComplete=true;
                    stopSelf(startId);
                    running=false;changed();
                }
            });
        });
    }
    private static String safe(Exception error){return error.getMessage()==null?"连接失败，请重试":error.getMessage();}
    private synchronized void status(String value){if(stopping.get())return;state=value;getSystemService(NotificationManager.class).notify(9,notification());changed(); }
    private void changed(){sendBroadcast(new Intent(UPDATE).setPackage(getPackageName()));}
    private Notification notification(){
        PendingIntent open=PendingIntent.getActivity(this,0,new Intent(this,NatPierceActivity.class),PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop=PendingIntent.getService(this,1,new Intent(this,NatPierceVpnService.class).setAction("stop"),PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this,"natpierce").setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle("Codex LAN · 皎月连").setContentText(state).setContentIntent(open).setOnlyAlertOnce(true).setShowWhen(false)
            .addAction(new Notification.Action.Builder(null,"断开组网",stop).build()).build();
    }
    @Override public void onRevoke(){
        Diagnostics.recordEvent("natpierce.vpn_revoked");
        stopNetwork("VPN 授权已撤销");
        SessionService.vpnInterrupted("natpierce");
    }
    @Override public void onDestroy(){stopNetwork(state);if(instance==this&&cleanupComplete)instance=null;super.onDestroy();}
}
