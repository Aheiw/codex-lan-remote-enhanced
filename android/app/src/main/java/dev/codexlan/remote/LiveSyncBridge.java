package dev.codexlan.remote;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

/** Local LiveSync endpoint for a single, explicitly pinned desktop. */
final class LiveSyncBridge implements AutoCloseable {
    private static volatile String state="等待连接";
    private static volatile long lastResponse;
    static String summary(){
        return state+(lastResponse==0?"":" · 最近响应 "+java.text.DateFormat.getDateTimeInstance().format(new java.util.Date(lastResponse)));
    }
    static LiveSyncBridge startForSession(String pin, Supplier<RemoteApi> current) {
        lastResponse=0;
        if(pin.isEmpty()){
            state="同步未启动 · 请安装为这台电脑构建的同步版 APK";
            return null;
        }
        if(!pin.equals(current.get().fingerprint)){
            state="同步未启动 · 电脑证书不匹配，请连接原电脑或更新同步版 APK";
            return null;
        }
        LiveSyncBridge bridge=new LiveSyncBridge(pin,current);
        bridge.start();
        return bridge;
    }
    private final String pin;
    private final Supplier<RemoteApi> current;
    interface Connector { Socket open(RemoteApi route) throws Exception; }
    private final Connector connector;
    private final int port;
    // An entry with no upstream socket is still negotiating TLS.
    private final Map<Socket,Socket> clients = new HashMap<>();
    private final ExecutorService workers = Executors.newCachedThreadPool();
    private volatile ServerSocket listener;
    private volatile boolean closed;

    LiveSyncBridge(String pin, Supplier<RemoteApi> current) {
        this(pin,current,15984,RemoteApi::openLiveSync);
    }
    LiveSyncBridge(String pin, Supplier<RemoteApi> current, int port, Connector connector) {
        this.pin = pin;
        this.current = current;
        this.port = port;
        this.connector = connector;
    }

    int listeningPort() {
        ServerSocket server=listener;
        return server==null||server.isClosed()?-1:server.getLocalPort();
    }

    void start() {
        state="正在启动同步通道";
        workers.execute(() -> {
            while(!closed)try (ServerSocket server = new ServerSocket(port, 16, InetAddress.getByName("127.0.0.1"))) {
                synchronized(this){
                    if(closed)return;
                    listener = server;
                    state="等待 Obsidian";
                }
                while (!closed) accept(server.accept());
            } catch (IOException error) {
                if(!closed){
                    state=error instanceof java.net.BindException?"本机同步端口被占用，正在重试":"本机同步监听失败，正在重试";
                    try{Thread.sleep(5000);}catch(InterruptedException stop){return;}
                }
            }
        });
    }

    private synchronized void accept(Socket client) throws IOException {
        RemoteApi route = current.get();
        if (closed || clients.size() >= 16 || route == null || !pin.equals(route.fingerprint)) {
            if(!closed)state=route==null?"等待电脑连接":!pin.equals(route.fingerprint)?"电脑证书不匹配":"同步连接已满";
            client.close();
            return;
        }
        clients.put(client,null);
        workers.execute(() -> serve(client, route));
    }

    private void serve(Socket client, RemoteApi route) {
        try (client; Socket desktop = connector.open(route)) {
            client.setSoTimeout(180000);
            synchronized(this){
                // A handover may have retired the client during the handshake.
                if(!clients.containsKey(client))return;
                clients.put(client,desktop);
                state="已连接";
                workers.execute(() -> copy(client, desktop,false));
            }
            copy(desktop, client,true);
        } catch (Exception error) {
            synchronized(this){
                if(clients.containsKey(client)){
                    Diagnostics.recordEvent("obsidian.connect_failed");
                    if(error instanceof javax.net.ssl.SSLException)state="同步连接失败 · 电脑证书或 TLS 握手异常";
                    else if(error instanceof java.net.SocketTimeoutException)state="同步连接超时 · 请检查当前网络";
                    else if(error instanceof java.net.ConnectException)state="电脑同步端口 15984 无法连接";
                    else state="同步连接失败 · "+error.getClass().getSimpleName();
                }
            }
        } finally {
            synchronized(this){
                if(clients.remove(client)!=null&&clients.isEmpty()&&state.equals("已连接"))state="等待 Obsidian";
            }
        }
    }

    private void copy(Socket source, Socket destination,boolean response) {
        try {
            InputStream input = source.getInputStream();
            OutputStream output = destination.getOutputStream();
            byte[] buffer = new byte[32768];
            int length;
            while ((length = input.read(buffer)) != -1){
                output.write(buffer,0,length);
                if(response)lastResponse=System.currentTimeMillis();
            }
            // A client may finish sending while it is still waiting for the reply.
            // TLS close_notify can also end reads, so leave that socket to serve().
            if(!response && !(destination instanceof javax.net.ssl.SSLSocket))destination.shutdownOutput();
        } catch (IOException interrupted) {
            if(interrupted instanceof javax.net.ssl.SSLException){
                synchronized(this){
                    Socket client=response?destination:source;
                    if(clients.containsKey(client)&&!client.isClosed()){
                        state="同步传输中断 · TLS 连接异常，请检查网络或切换线路";
                        Diagnostics.recordEvent("obsidian.tls_interrupted");
                    }
                }
            }
            closeSocket(source);
            closeSocket(destination);
        }
    }

    synchronized void routeChanged() {
        state=closed?"已暂停":"切换线路，等待重新连接";
        // Free all slots immediately. Closing TLS can block and must stay off the main thread.
        clients.forEach((client,desktop)->{
            closeSocket(client);
            if(desktop!=null)workers.execute(()->closeSocket(desktop));
        });
        clients.clear();
    }

    private static void closeSocket(Socket socket){
        try { socket.close(); } catch (IOException ignored) {}
    }

    @Override public synchronized void close() {
        if(closed)return;
        closed = true;
        try { if (listener != null) listener.close(); } catch (IOException ignored) {}
        routeChanged();
        workers.shutdown();
    }
}
