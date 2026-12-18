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
            try (ServerSocket server = new ServerSocket(15984, 16, InetAddress.getByName("127.0.0.1"))) {
                listener = server;
                while (!closed) {
                    Socket client = server.accept();
                    RemoteApi route = current.get();
                    if (closed || clients.size() >= 16 || route == null || !pin.equals(route.fingerprint)) {
                        client.close();
                        continue;
                    }
                    clients.add(client);
                    workers.execute(() -> serve(client, route));
                }
            } catch (IOException error) {
                if (!closed) android.util.Log.w("LiveSync", "Local sync port unavailable");
            }
        });
    }

    private void serve(Socket client, RemoteApi route) {
        try (client; Socket desktop = route.openLiveSync()) {
            client.setSoTimeout(180000);
            workers.execute(() -> copy(client, desktop));
            copy(desktop, client);
        } catch (Exception ignored) {
            // LiveSync reconnects on its next replication attempt.
        } finally {
            clients.remove(client);
        }
    }

    private static void copy(Socket source, Socket destination) {
        try (source; destination) {
            InputStream input = source.getInputStream();
            OutputStream output = destination.getOutputStream();
            byte[] buffer = new byte[32768];
            int length;
            while ((length = input.read(buffer)) != -1) output.write(buffer, 0, length);
        } catch (IOException ignored) {
            // Either side can finish a long poll or disconnect.
        }
    }

    void routeChanged() {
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
