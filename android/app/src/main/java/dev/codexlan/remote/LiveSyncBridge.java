package dev.codexlan.remote;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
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
    private final String pin;
    private final Supplier<RemoteApi> current;
    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();
    private final ExecutorService workers = Executors.newCachedThreadPool();
    private volatile ServerSocket listener;
    private volatile boolean closed;

    LiveSyncBridge(String pin, Supplier<RemoteApi> current) {
        this.pin = pin;
        this.current = current;
    }

    void start() {
        workers.execute(() -> {
            while(!closed)try (ServerSocket server = new ServerSocket(15984, 16, InetAddress.getByName("127.0.0.1"))) {
                listener = server;
                state="等待 Obsidian";
                while (!closed) {
                    Socket client = server.accept();
                    RemoteApi route = current.get();
                    if (closed || clients.size() >= 16 || route == null || !pin.equals(route.fingerprint)) {
                        state=route==null?"等待电脑连接":!pin.equals(route.fingerprint)?"电脑证书不匹配":"同步连接已满";
                        client.close();
                        continue;
                    }
                    clients.add(client);
                    workers.execute(() -> serve(client, route));
                }
            } catch (IOException error) {
                if(!closed){
                    state="本机同步端口被占用，正在重试";
                    try{Thread.sleep(5000);}catch(InterruptedException stop){return;}
                }
            }
        });
    }

    private void serve(Socket client, RemoteApi route) {
        try (client; Socket desktop = route.openLiveSync()) {
            client.setSoTimeout(180000);
            state="已连接";
            workers.execute(() -> copy(client, desktop,false));
            copy(desktop, client,true);
        } catch (Exception ignored) {
            state="同步连接失败 · "+ignored.getClass().getSimpleName();
        } finally {
            clients.remove(client);
            if(clients.isEmpty()&&state.equals("已连接"))state="等待 Obsidian";
        }
    }

    private static void copy(Socket source, Socket destination,boolean response) {
        try (source; destination) {
            InputStream input = source.getInputStream();
            OutputStream output = destination.getOutputStream();
            byte[] buffer = new byte[32768];
            int length;
            while ((length = input.read(buffer)) != -1){
                output.write(buffer,0,length);
                if(response)lastResponse=System.currentTimeMillis();
            }
        } catch (IOException ignored) {
            // Either side can finish a long poll or disconnect.
        }
    }

    void routeChanged() {
        state=closed?"已暂停":"切换线路，等待重新连接";
        for (Socket client : clients) {
            try { client.close(); } catch (IOException ignored) {}
        }
    }

    @Override public void close() {
        closed = true;
        try { if (listener != null) listener.close(); } catch (IOException ignored) {}
        routeChanged();
        workers.shutdown();
    }
}
