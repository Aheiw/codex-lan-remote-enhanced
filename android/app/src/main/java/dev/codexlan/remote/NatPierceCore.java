package dev.codexlan.remote;

import android.content.Context;
import dalvik.system.DexClassLoader;
import org.json.JSONObject;
import java.io.*;
import java.net.URL;
import java.security.MessageDigest;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.zip.ZipFile;
import javax.net.ssl.HttpsURLConnection;

/** All Go entry points run on WORK: the official core owns one process-wide session. */
final class NatPierceCore {
    static final ExecutorService WORK = Executors.newSingleThreadExecutor();
    static final String VERSION = "1.06";
    static final String SOURCE = "https://download.natpierce.cn/android/NatPierce-v1.06.apk";
    static final String SHA256 = "cb59ee0a67e1866ce4c2f09559af1afda7848754363f7131fe3650df4ac6ff39";
    private static NatPierceCore instance;
    private final Class<?> app;
    private String account = "", passwordDigest = "";
    private NatPierceCore(Class<?> app) { this.app=app; }

    static NatPierceCore load(Context context, Consumer<String> status) throws Exception {
        if (instance != null) return instance;
        if (android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE) > 4096)
            throw new Exception("皎月连官方 v1.06 内核使用 4 KB 页，此设备为 16 KB 页。请暂用外部皎月连，等待官方兼容内核。");
        File root = new File(context.getFilesDir(), "natpierce/"+SHA256);
        if (!root.isDirectory() && !root.mkdirs()) throw new IOException("无法准备皎月连内核目录");
        File apk = new File(root,"official.apk");
        if (!apk.isFile() || !SHA256.equals(hash(apk))) {
            if (apk.exists() && !apk.delete()) throw new IOException("无法更新皎月连内核文件");
            if(!unpackBundled(context,apk,status)) {
                status.accept("首次使用：从皎月连官网下载内核（约 26 MB）…");
                download(apk, status);
            }
        }
        if (!apk.setReadOnly()) throw new IOException("无法保护皎月连内核文件");
        File lib = new File(root,"lib");
        if (!lib.isDirectory() && !lib.mkdirs()) throw new IOException("无法准备原生库目录");
        File nativeFile = new File(lib,"libgojni.so");
        // Always extract from the hash-verified APK, never trust a stale extracted library.
        if (nativeFile.exists() && !nativeFile.delete()) throw new IOException("无法刷新原生库");
        try (ZipFile archive = new ZipFile(apk)) {
            java.util.zip.ZipEntry entry=null;
            for(String abi:android.os.Build.SUPPORTED_ABIS){entry=archive.getEntry("lib/"+abi+"/libgojni.so");if(entry!=null)break;}
            if (entry == null || entry.getSize()<1 || entry.getSize()>32*1024*1024) throw new IOException("官方内核缺少此设备架构的原生库");
            try (InputStream input=archive.getInputStream(entry);FileOutputStream out=new FileOutputStream(nativeFile)) {
                if (!nativeFile.setReadOnly()) throw new IOException("无法保护原生库文件");
                copy(input,out); out.getFD().sync();
            }
        }
        status.accept("正在加载官方皎月连 v"+VERSION+" 内核…");
        try {
            DexClassLoader loader = new DexClassLoader(apk.getAbsolutePath(),context.getCodeCacheDir().getAbsolutePath(),lib.getAbsolutePath(),context.getClassLoader());
            loader.loadClass("go.Seq").getMethod("setContext",Context.class).invoke(null,context.getApplicationContext());
            Class<?> api=Class.forName("app.App",true,loader);
            api.getMethod("getVersion").invoke(null); // Verify JNI binding before accepting credentials.
            instance=new NatPierceCore(api); return instance;
        } catch (Throwable failure) { throw new Exception("皎月连官方内核加载失败，请重新启动应用；如仍失败请使用外部皎月连。"); }
    }
    private static boolean unpackBundled(Context context,File target,Consumer<String> status)throws Exception{
        InputStream asset;
        try{asset=context.getAssets().open("natpierce/official-v1.06.apk");}
        catch(FileNotFoundException absent){return false;}
        status.accept("正在准备内置皎月连 v"+VERSION+"…");
        boolean success=false;
        try(InputStream input=asset;FileOutputStream out=new FileOutputStream(target)){
            if(!target.setReadOnly())throw new IOException("无法保护内核文件");
            copy(input,out);out.getFD().sync();
            if(!SHA256.equals(hash(target)))throw new IOException("内置皎月连内核校验失败，请重新安装完整 APK");
            success=true;return true;
        }finally{if(!success)target.delete();}
    }
    private static void download(File target, Consumer<String> status) throws Exception {
        File partial = new File(target.getParentFile(),"download.part");
        if(partial.exists()&&!partial.delete())throw new IOException("无法清理未完成的内核下载");
        HttpsURLConnection connection=(HttpsURLConnection)new URL(SOURCE).openConnection();
        connection.setInstanceFollowRedirects(false);connection.setConnectTimeout(15000);connection.setReadTimeout(20000);
        boolean success=false;
        try {
            if(connection.getResponseCode()!=200)throw new IOException("官网内核下载暂不可用，请稍后重试");
            MessageDigest digest=MessageDigest.getInstance("SHA-256");long count=0,last=0;
            try(InputStream input=connection.getInputStream();FileOutputStream out=new FileOutputStream(partial)) {
                // Android 14+ requires dynamic code to be read-only before bytes are written.
                if(!partial.setReadOnly())throw new IOException("无法保护下载文件");
                byte[] block=new byte[65536];int n;
                while((n=input.read(block))!=-1){
                    count+=n;if(count>40*1024*1024)throw new IOException("官网内核与已核验版本不符");
                    digest.update(block,0,n);out.write(block,0,n);
                    if(System.currentTimeMillis()-last>500){last=System.currentTimeMillis();status.accept("正在下载官方内核："+(count/1024/1024)+" / 26 MB");}
                }
                out.getFD().sync();
            }
            if(!SHA256.equals(hex(digest.digest())))throw new IOException("官方内核校验不符，未加载。请等待客户端更新适配。");
            if(!partial.renameTo(target))throw new IOException("无法保存官方内核");success=true;
        } finally {connection.disconnect();if(!success)partial.delete();}
    }
    private static String hash(File file)throws Exception{
        MessageDigest digest=MessageDigest.getInstance("SHA-256");try(InputStream in=new FileInputStream(file)){byte[] b=new byte[65536];int n;while((n=in.read(b))!=-1)digest.update(b,0,n);}return hex(digest.digest());
    }
    private static void copy(InputStream input,OutputStream output)throws IOException{byte[] block=new byte[65536];int n;while((n=input.read(block))!=-1)output.write(block,0,n);}
    private static String hex(byte[] bytes){StringBuilder s=new StringBuilder();for(byte b:bytes)s.append(String.format(java.util.Locale.ROOT,"%02x",b&255));return s.toString();}
    private Object invoke(String name,Class<?>[] types,Object... args)throws Exception{
        try{return app.getMethod(name,types).invoke(null,args);}catch(Throwable failure){throw new Exception("皎月连内核调用失败，请重新连接");}
    }
    String text(String name)throws Exception{return (String)invoke(name,new Class<?>[0]);}
    String serverCidr(){try{String value=text("getServerCIDR");return value==null?"":value.trim();}catch(Exception ignored){return "";}}
    boolean connected(){try{return Boolean.TRUE.equals(invoke("connectioned",new Class<?>[0]));}catch(Exception ignored){return false;}}
    void close() {try{invoke("closeHole",new Class<?>[0]);}catch(Exception ignored){}}
    void logout(){close();try{invoke("logOut",new Class<?>[0]);}catch(Exception ignored){}account="";passwordDigest="";}
    static void logoutLoaded(){if(instance!=null)instance.logout();}
    void prepareNetwork(Context context)throws Exception{
        // Give the core a physical LAN address, never an address from our own TUN.
        android.net.ConnectivityManager manager=context.getSystemService(android.net.ConnectivityManager.class);
        String local="";
        for(android.net.Network network:manager.getAllNetworks()){
            android.net.NetworkCapabilities capabilities=manager.getNetworkCapabilities(network);
            android.net.LinkProperties properties=manager.getLinkProperties(network);
            if(capabilities==null||properties==null||capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN))continue;
            for(android.net.LinkAddress address:properties.getLinkAddresses())
                if(address.getAddress() instanceof java.net.Inet4Address&&LanDiscovery.privateIp(address.getAddress().getHostAddress())){local=address.getAddress().getHostAddress();break;}
            if(!local.isEmpty())break;
        }
        invoke("setLanIP",new Class<?>[]{String.class},local);
    }
    JSONObject login(Context context, JSONObject config)throws Exception{
        return login(context,config,false);
    }
    JSONObject login(Context context, JSONObject config, boolean force)throws Exception{
        String user=config.optString("username"),password=config.optString("password");
        if(user.trim().isEmpty()||password.isEmpty())throw new Exception("请先填写皎月连账号和密码");
        String digest=hex(MessageDigest.getInstance("SHA-256").digest(password.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        if(force||!user.equals(account)||!digest.equals(passwordDigest)){
            if(!account.isEmpty())logout();
            long result=((Number)invoke("login",new Class<?>[]{String.class,String.class,String.class,String.class},user,password,config.optString("pcid"),"Codex LAN · "+android.os.Build.MODEL)).longValue();
            if(result<0)throw new Exception("皎月连登录失败（"+result+"），请检查账号、密码和网络");
            account=user;passwordDigest=digest;
            config.put("pcid",text("getMyPCID").split("\\|",-1)[0]);
            new SecureSession(context,"natpierce").save(config);
        }
        return config;
    }
    void penetrate(String target,String password,boolean shortId)throws Exception{
        long result=((Number)invoke("penetrate",new Class<?>[]{String.class,String.class,boolean.class},target,password,shortId)).longValue();
        if(result!=1)throw new Exception("皎月连连接未成功（"+result+"）。请确认电脑在线、识别码和访问密码正确。");
        try{Thread.sleep(300);}catch(InterruptedException e){Thread.currentThread().interrupt();}
    }
    long localPort()throws Exception{return ((Number)invoke("getLoclPort",new Class<?>[0])).longValue();}
    byte[] xorKey()throws Exception{return ((byte[])invoke("getXorKey",new Class<?>[0])).clone();}
}
