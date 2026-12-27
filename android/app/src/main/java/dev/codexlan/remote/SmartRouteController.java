package dev.codexlan.remote;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import dev.codexlan.remote.SmartRoutePolicy.Target;
import java.lang.ref.WeakReference;
import java.net.URI;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.json.JSONObject;

/** One speculative route at a time. The current session remains authoritative until verification. */
final class SmartRouteController {
    static final String ACTION_START = "dev.codexlan.remote.SMART_EASYTIER";
    private static final String REQUEST = "smartRequest";
    // Both the service start and Activity lifecycle run on the main thread.
    private static WeakReference<SmartRouteController> starting = new WeakReference<>(null);
    private static long sequence;

    private final Activity activity;
    private final ExecutorService worker;
    private final ConnectionController.Host host;
    private final BooleanSupplier choosingRoute;
    private final Consumer<String> notifyUser;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final SmartRoutePolicy policy = new SmartRoutePolicy();
    private final Runnable evaluate = this::tick;
    private volatile Attempt active;

    private final class Attempt {
        final long id = ++sequence;
        final RemoteApi original = host.api();
        final int generation = host.generation();
        final SecureSession connection = new SecureSession(activity);
        final SecureSession vpn = new SecureSession(activity, "easytier");
        final Target target;
        final long network, deadline;
        RemoteApi candidate;
        boolean startedVpn, verifying;
        long verifyAt, version;

        Attempt(Target target, long network, long now) {
            this.target = target;
            this.network = network;
            deadline = now + (target == Target.LAN ? 15000 : 65000);
            version = EasyTierVpnService.interfaceVersion();
        }
    }

    SmartRouteController(Activity activity, ExecutorService worker, ConnectionController.Host host,
                         BooleanSupplier choosingRoute, Consumer<String> notifyUser) {
        this.activity = activity;
        this.worker = worker;
        this.host = host;
        this.choosingRoute = choosingRoute;
        this.notifyUser = notifyUser;
    }

    void start() {
        handler.removeCallbacks(evaluate);
        if (host.isVisible() && NetworkSettings.smartRouteEnabled(activity)) handler.post(evaluate);
    }

    void stop() {
        handler.removeCallbacksAndMessages(null);
        cancel();
    }

    private void cancel() {
        policy.reset();
        Attempt attempt = active;
        active = null;
        if (starting.get() == this) starting.clear();
        if (attempt == null) return;
        if (attempt.candidate != null) attempt.candidate.retireReadChannel();
        // Do not tear down an existing tunnel, or a tunnel adopted by a newer session.
        if (attempt.startedVpn && EasyTierVpnService.running && !PairingCoordinator.busy()
                && "lan".equals(mode()) && !attempt.candidate.hasActiveUploads()) {
            EasyTierVpnService.disconnect(activity);
        }
    }

    private String mode() {
        return NetworkSettings.preferences(activity).getString("networkMode", "");
    }

    private Target desired() {
        RemoteApi api = host.api();
        if (api == null || api.token == null || api.token.isEmpty() || activity.isDestroyed() || activity.isFinishing()
                || host.isGuideVisible() || choosingRoute.getAsBoolean() || SessionService.waitingOnNatPiercePage
                || SessionService.phase == SessionService.ConnectionPhase.PAUSED) return Target.NONE;
        var session = new SmartRoutePolicy.Session(NetworkSettings.smartRouteEnabled(activity), host.isVisible(),
            NetworkSettings.smartRoutePaused(activity), host.isSending(), PairingCoordinator.busy(), api.hasActiveUploads());
        Attempt attempt = active;
        return session.target(mode(), host.smartRouteLink(), attempt != null && attempt.startedVpn);
    }

    private boolean current(Attempt attempt) {
        return active == attempt && host.api() == attempt.original && host.generation() == attempt.generation
            && SystemClock.elapsedRealtime() < attempt.deadline && desired() == attempt.target
            && NetworkSettings.smartNetwork(activity, attempt.target) == attempt.network
            && (attempt.target != Target.LAN || attempt.version == EasyTierVpnService.interfaceVersion());
    }

    private void tick() {
        if (!host.isVisible() || activity.isDestroyed() || !NetworkSettings.smartRouteEnabled(activity)) {
            stop();
            return;
        }
        long now = SystemClock.elapsedRealtime();
        long nextCheck = 2000;
        Attempt attempt = active;
        if (attempt == null) {
            Target target = desired();
            long network = NetworkSettings.smartNetwork(activity, target);
            if (network == 0 && target != Target.NONE) nextCheck = 8000;
            if (policy.ready(target, network, now)) {
                Attempt next = new Attempt(target, network, now);
                active = next;
                JSONObject state = host.currentState();
                JSONObject hints = state == null ? null : state.optJSONObject("connectionAddresses");
                worker.execute(() -> prepare(next, hints));
            }
        } else if (now >= attempt.deadline) {
            failed(attempt, null);
        } else if (!current(attempt)) {
            cancel();
        } else if (attempt.candidate != null && !attempt.verifying && now >= attempt.verifyAt) {
            if (attempt.target == Target.LAN || EasyTierVpnService.isReady()) {
                verify(attempt);
            } else if (!EasyTierVpnService.running && starting.get() != this) {
                failed(attempt, null);
            }
        }
        handler.postDelayed(evaluate, active == null ? nextCheck : 750);
    }

    private void prepare(Attempt attempt, JSONObject hints) {
        try {
            RemoteApi original = attempt.original;
            JSONObject saved = attempt.connection.load();
            String expected = attempt.target == Target.LAN ? "easytier" : "lan";
            if (active != attempt || !ConnectionProfile.matches(saved, original.address, original.fingerprint, original.token)
                    || !expected.equals(mode()) || !expected.equals(saved.optString("lastMode", expected))) {
                handler.post(() -> failed(attempt, null));
                return;
            }
            JSONObject addresses = saved.optJSONObject("addresses");
            String nat = addresses == null ? "" : addresses.optString("natpierce");
            if (attempt.target == Target.LAN) {
                List<String> targets = DirectConnection.lanTargets(saved, hints);
                RemoteApi candidate = findLan(attempt, targets, nat);
                handler.post(() -> prepared(attempt, candidate));
            } else {
                JSONObject config = attempt.vpn.load();
                String previous = addresses == null ? "" : addresses.optString("easytier");
                String address = easyTierAddress(config, previous, original.address, nat);
                RemoteApi candidate = address.isEmpty() ? null : new RemoteApi(address, original.fingerprint, original.token);
                handler.post(() -> prepared(attempt, candidate));
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            handler.post(() -> failed(attempt, null));
        } catch (Exception error) {
            handler.post(() -> failed(attempt, error));
        }
    }

    static String easyTierAddress(JSONObject config, String previous, String original, String nat) throws Exception {
        if (config == null) return "";
        String address = NetworkSettings.easyTierTarget(config, previous);
        if (address.isEmpty() || !SmartRoutePolicy.distinctHosts(original, address, nat)) return "";
        boolean dhcp = config.optBoolean("dhcp");
        EasyTierProfile profile = new EasyTierProfile(config.getString("name"), config.optString("secret"),
            config.getString(dhcp ? "networkCidr" : "cidr"), EasyTierProfile.updatedPeers(config.getString("peers")), dhcp);
        // The provisional VPN must not capture traffic for the still-selected LAN computer.
        if (profile.address.equals(new URI(original).getHost()) || profile.containsComputer(original)) return "";
        return profile.containsComputer(address) ? address : "";
    }

    private RemoteApi findLan(Attempt attempt, List<String> targets, String nat) throws Exception {
        RemoteApi original = attempt.original;
        AtomicReference<Exception> denied = new AtomicReference<>();
        RemoteApi winner = LanRecovery.race(targets.subList(0, Math.min(3, targets.size())), null,
            found -> LanDiscovery.listen(activity, original.fingerprint, row -> found.accept(row.optString("address"))),
            address -> SmartRoutePolicy.distinctHosts(original.address, address, nat) && LanRecovery.outsideTunnel(address)
                && LanDiscovery.privateIp(new URI(address).getHost())
                ? new RemoteApi(address, original.fingerprint, original.token) : null,
            (candidate, deadline) -> {
                try { LanRecovery.verify(candidate, deadline); }
                catch (Exception error) {
                    if (!ReconnectPolicy.retryAfterCooldown(error)) denied.compareAndSet(null, error);
                    throw error;
                }
            }, () -> active == attempt && denied.get() == null && !PairingCoordinator.busy() && !original.hasActiveUploads(), 6000);
        if (denied.get() != null) throw denied.get();
        return winner;
    }

    private void prepared(Attempt attempt, RemoteApi candidate) {
        if (active != attempt) return;
        if (!current(attempt)) { cancel(); return; }
        if (candidate == null || candidate.hasActiveUploads() || !attempt.connection.hasUnchangedSnapshot()) {
            failed(attempt, null);
            return;
        }
        attempt.candidate = candidate;
        if (attempt.target == Target.LAN) {
            // Confirm the same authenticated address a second time after the initial discovery race.
            attempt.verifyAt = SystemClock.elapsedRealtime() + 1500;
        } else if (!EasyTierVpnService.running) {
            starting = new WeakReference<>(this);
            try {
                activity.startForegroundService(new Intent(activity, EasyTierVpnService.class)
                    .setAction(ACTION_START).putExtra(REQUEST, attempt.id));
            } catch (IllegalStateException | SecurityException unavailable) { failed(attempt, null); }
        }
    }

    /** Consume the queued start only while its foreground request is still eligible. */
    static boolean allowStart(Context context, Intent intent) {
        SmartRouteController controller = starting.get();
        Attempt attempt = controller == null ? null : controller.active;
        if (attempt == null || attempt.target != Target.EASYTIER || intent == null || !ACTION_START.equals(intent.getAction())
                || intent.getLongExtra(REQUEST, -1) != attempt.id) return false;
        starting.clear();
        if (EasyTierVpnService.running || !controller.current(attempt) || !attempt.connection.hasUnchangedSnapshot()
                || !attempt.vpn.hasUnchangedSnapshot() || !NetworkSettings.availableForVpn(context, true, false)) return false;
        attempt.startedVpn = true;
        return true;
    }

    private void verify(Attempt attempt) {
        RemoteApi candidate = attempt.candidate;
        if (attempt.target == Target.EASYTIER) {
            if (!attempt.vpn.hasUnchangedSnapshot() || !EasyTierVpnService.ownsAddress(candidate.address)) {
                failed(attempt, null);
                return;
            }
            attempt.version = EasyTierVpnService.interfaceVersion();
        }
        attempt.verifying = true;
        worker.execute(() -> {
            if (active != attempt) return;
            try {
                DirectConnection.verifySession(candidate::probe);
                handler.post(() -> commit(attempt));
            } catch (Exception error) {
                handler.post(() -> {
                    if (active != attempt) return;
                    if (attempt.target == Target.EASYTIER && current(attempt)
                            && ReconnectPolicy.waitForEasyTier(error, EasyTierVpnService.interfaceAgeMs())) {
                        attempt.verifying = false;
                        attempt.verifyAt = SystemClock.elapsedRealtime() + 1500;
                    } else failed(attempt, error);
                });
            }
        });
    }

    private void commit(Attempt attempt) {
        if (active != attempt) return;
        RemoteApi candidate = attempt.candidate;
        boolean lan = attempt.target == Target.LAN;
        if (!current(attempt) || !attempt.connection.hasUnchangedSnapshot() || attempt.version != EasyTierVpnService.interfaceVersion()
                || (lan ? !LanRecovery.outsideTunnel(candidate.address)
                    : !attempt.vpn.hasUnchangedSnapshot() || !EasyTierVpnService.ownsAddress(candidate.address))) {
            cancel();
            return;
        }
        // Reserve the old upload scope briefly. Do not hold the upload monitor while entering NetworkSettings.
        if (!attempt.original.rebuildWhenUploadsIdle(() -> !candidate.hasActiveUploads())) {
            cancel();
            return;
        }
        try {
            String mode = lan ? "lan" : "easytier";
            JSONObject offline = MobileState.offline(host.currentState());
            NetworkSettings.saveSmartRoute(activity, attempt.original, candidate, mode);
            active = null;
            policy.switched(SystemClock.elapsedRealtime());
            if (lan && EasyTierVpnService.running) EasyTierVpnService.disconnect(activity);
            host.onSmartRouteSwitched(candidate, offline, mode);
        } catch (Exception error) {
            if (active == attempt) failed(attempt, null);
            else notifyUser.accept("线路已验证，请回到前台恢复同步");
        } finally {
            attempt.original.uploadNetworkReady();
        }
    }

    private void failed(Attempt attempt, Exception error) {
        if (active != attempt) return;
        if (error != null && !current(attempt)) { cancel(); return; }
        policy.failed(attempt.network, SystemClock.elapsedRealtime());
        cancel();
        if (error != null && !ReconnectPolicy.retryAfterCooldown(error)) {
            NetworkSettings.setSmartRoute(activity, false);
            notifyUser.accept("智能线路已关闭，请检查电脑授权、证书和组网配置");
        }
    }
}
