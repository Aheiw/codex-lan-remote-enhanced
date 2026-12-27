package dev.codexlan.remote;

import android.content.Context;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Read-only recovery for one paired computer. Only the caller may save a winning route. */
final class LanRecovery {
    interface Discovery { void listen(Consumer<String> found) throws Exception; }
    interface Candidate { RemoteApi create(String address) throws Exception; }
    interface Verification { void verify(RemoteApi api, long deadline) throws Exception; }
    private interface Event {}
    private record Found(String address) implements Event {}
    private record Checked(RemoteApi api, boolean valid) implements Event {}
    private static final Event FINISHED = new Event() {};

    static boolean outsideTunnel(String address) {
        return !EasyTierVpnService.ownsAddress(address) && !NatPierceVpnService.ownsAddress(address);
    }

    static RemoteApi find(Context context, RemoteApi owner, List<String> saved, String failed,
                          BooleanSupplier current) throws InterruptedException {
        return race(saved, failed, found -> LanDiscovery.listen(context, owner.fingerprint,
                row -> found.accept(row.optString("address")), failed != null),
            address -> outsideTunnel(address) ? new RemoteApi(address,owner.fingerprint,owner.token) : null,
            LanRecovery::verify, current, 6000);
    }

    static void verify(RemoteApi api, long deadline) throws Exception {
        DirectConnection.verifySession((path, timeout) -> {
            long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (remaining <= 0) throw new java.net.SocketTimeoutException();
            int limit = "/v1/session".equals(path) ? 1800 : 3500;
            return api.probe(path, (int)Math.min(remaining,limit));
        });
    }

    static RemoteApi race(List<String> saved, String failed, Discovery discovery, Candidate create, Verification check,
                          BooleanSupplier current, int budgetMs) throws InterruptedException {
        long started = System.nanoTime(), deadline = started + TimeUnit.MILLISECONDS.toNanos(budgetMs);
        var pending = new ArrayDeque<>(saved);
        // Wi-Fi can recover without an IP change. Only a fresh beacon may reintroduce this route.
        if (failed != null) pending.removeIf(failed::equals);
        var discovered = new ArrayDeque<String>();
        var tried = new HashSet<String>();
        var active = new HashSet<RemoteApi>();
        var events = new LinkedBlockingQueue<Event>();
        var workers = Executors.newFixedThreadPool(3);
        boolean searching = false, finished = false;
        try {
            while (current.getAsBoolean() && !Thread.currentThread().isInterrupted()) {
                long now = System.nanoTime(), remaining = deadline - now;
                if (remaining <= 0) break;
                // Let a healthy saved route win without sending a broadcast. A slow route
                // must not hold up discovery or the next authenticated connection.
                long grace = TimeUnit.MILLISECONDS.toNanos(150) - (now - started);
                if (!searching && (grace <= 0 || active.isEmpty() && pending.isEmpty())) {
                    searching = true;
                    workers.execute(() -> {
                        try { discovery.listen(address -> events.add(new Found(address))); }
                        catch (Exception unavailable) { /* Broadcasts are optional. */ }
                        finally { events.add(FINISHED); }
                    });
                }
                // Briefly reserve the second slot for a live reply before trying another old IP.
                boolean nextSaved = active.isEmpty() || finished || grace <= -TimeUnit.MILLISECONDS.toNanos(100);
                if (active.size() < 2 && (!discovered.isEmpty() || nextSaved && !pending.isEmpty())) {
                    String address = discovered.isEmpty() ? pending.removeFirst() : discovered.removeFirst();
                    if (!tried.add(address)) continue;
                    RemoteApi api;
                    try { api = create.create(address); }
                    catch (Exception invalid) { continue; }
                    if (api == null) continue;
                    active.add(api);
                    workers.execute(() -> {
                        boolean valid = false;
                        try { check.verify(api, deadline); valid = true; }
                        catch (Exception unavailable) { /* Never relax the pin or request new credentials. */ }
                        finally { events.add(new Checked(api, valid)); }
                    });
                    continue;
                }
                if (finished && active.isEmpty()) break;
                long wait = Math.min(remaining, searching ? TimeUnit.MILLISECONDS.toNanos(100) : grace);
                Event event = events.poll(wait, TimeUnit.NANOSECONDS);
                if (event == FINISHED) finished = true;
                else if (event instanceof Found found) discovered.addLast(found.address);
                else if (event instanceof Checked checked) {
                    active.remove(checked.api);
                    if (checked.valid && deadline - System.nanoTime() > 0 && current.getAsBoolean()) return checked.api;
                }
            }
            return null;
        } finally {
            for (RemoteApi api : active) api.retireReadChannel();
            workers.shutdownNow();
        }
    }
}
