package dev.codexlan.remote;

import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.IBinder;
import android.os.Build;
import android.os.SystemClock;
import org.json.JSONObject;
import org.json.JSONArray;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Owns background sync; the Activity renders this snapshot or the encrypted cache. */
public final class SessionService extends Service {
    enum ConnectionPhase { IDLE, WAITING, PAUSED, CONNECTING, CONNECTED, ERROR }
    static final String UPDATE = "dev.codexlan.remote.STATE_CHANGED";
    static final String USAGE_UPDATE = "dev.codexlan.remote.USAGE_CHANGED";
    static final String ACTION_REFRESH_CATALOG = "refresh-catalog";
    static final String ACTION_RESUME_NETWORK = "resume-network";
    static final String ACTION_FOREGROUND = "foreground";
    static final String ACTION_THREAD_REMOVED = "thread-removed";
    static final String ACTION_ARCHIVE = "archive-thread";
    // Main-thread only. Keep pending actions across drawer and Activity recreation.
    static final PendingArchives archives = new PendingArchives();
    static final SidebarStatus sidebarStatus = new SidebarStatus();
    private final ExecutorService archiveWorker = Executors.newSingleThreadExecutor();
    static final String ACTION_THREAD_RENAMED = "thread-renamed";
    static final String ACTION_THREAD_CREATED = "thread-created";
    static final String ACTION_RECHECK_SELECTION = "recheck-selection";
    static volatile JSONObject usage;
    private final ExecutorService usageWorker=Executors.newSingleThreadExecutor();
    private final java.util.concurrent.atomic.AtomicBoolean usageLoading=new java.util.concurrent.atomic.AtomicBoolean();
    private volatile long usageFetchedAt;
    private volatile RemoteApi usageApi;
    static volatile JSONObject latest;
    static volatile ConnectionPhase phase = ConnectionPhase.IDLE;
    static volatile String message = "尚未连接";
    static volatile boolean foreground;
    static volatile boolean waitingOnNatPiercePage;
    private static volatile SessionService active;
    static String liveSyncWaitSuffix(JSONObject thread) {
        if (thread == null || !"snapshot".equals(thread.optString("liveSyncStage"))) return "";
        long waitMs = thread.optLong("liveSyncWaitMs", -1);
        return waitMs >= 1000 ? "，已等待 " + (waitMs / 1000) + " 秒" : "";
    }
    private final ReconnectPolicy recovery = new ReconnectPolicy();
    private final SessionRecovery syncRecovery = new SessionRecovery();
    private final Object wakeLock = new Object();
    private volatile boolean awaitingTunnel;
    private volatile long tunnelWaitStarted;
    private volatile long verifiedEasyTier = -1;
    private volatile int syncFailures;
    private volatile boolean stopped, started;
    private volatile String selection = "";
    private volatile long selectionRequest;
    private volatile String recoveredSelectionFrom = "";
    private volatile long refreshVersion;
    private volatile long createdEpoch = -1;
    private volatile RemoteApi api;
    private SecureSession connectionStore;
    private final SyncWaitTracker syncWait = new SyncWaitTracker();
    private LiveSyncBridge liveSync;
    private HistoryCache cache;
    private final ExecutorService cacheWorker=Executors.newSingleThreadExecutor();
    private volatile AsyncHistorySnapshotWriter historyWriter;
    static volatile String cacheFailure="";
    private void syncConnectedMessage() {
        if (phase != ConnectionPhase.CONNECTED) return;
        message = cacheFailure.isEmpty() ? "已连接" : "已连接，但本地历史保存失败（" + cacheFailure + "）";
    }
    private static boolean historyReady(JSONObject thread) {
        if (thread == null || thread.optBoolean("historyPending")) return false;
        if (thread.has("historyReady")) return thread.optBoolean("historyReady");
        return thread.optBoolean("ready") && thread.optJSONArray("turns") != null;
    }
    private JSONObject selectedThread(JSONObject state) {
        if (state == null) return null;
        JSONArray threads = state.optJSONArray("threads");
        if (threads == null) return null;
        for (int i = 0; i < threads.length(); i++) {
            JSONObject thread = threads.optJSONObject(i);
            if (thread != null && selection.equals(thread.optString("id"))) return thread;
        }
        return null;
    }
    private void setConnecting(String nextMessage) {
        boolean changed = phase != ConnectionPhase.CONNECTING || !nextMessage.equals(message);
        phase = ConnectionPhase.CONNECTING;
        message = nextMessage;
        if (changed && !stopped) broadcast();
    }
    private synchronized void updatePhaseForState(JSONObject state) {
        if (stopped || syncRecovery.blocked()) return;
        if (state == null || !state.optBoolean("online")) {
            syncWait.reset();
            Diagnostics.recordState("sync", "offline");
            return;
        }
        JSONObject thread = selectedThread(state);
        if (thread == null) {
            syncWait.waiting(selection, refreshVersion, SystemClock.elapsedRealtime());
            Diagnostics.recordState("sync", catalogSynced ? "waiting_chat" : "waiting_catalog");
            setConnecting(catalogSynced ? "已连接电脑，正在等待所选聊天…" : "已连接电脑，正在同步会话列表…");
        } else if (MobileState.liveStatusReady(thread)) {
            Diagnostics.recordState("sync", MobileState.terminalStatusReady(thread) ? "ready" : "ready_history_pending");
            long waitMillis = syncWait.ready(selection, refreshVersion, SystemClock.elapsedRealtime());
            if (waitMillis >= 0) Diagnostics.recordPhase("sync.await_desktop_ready", waitMillis);
            phase = ConnectionPhase.CONNECTED;
            syncConnectedMessage();
        } else {
            syncWait.waiting(selection, refreshVersion, SystemClock.elapsedRealtime());
            String status = thread.optString("liveSyncStatus");
            String stage = thread.optString("liveSyncStage");
            if ("retrying".equals(status)) {
                Diagnostics.recordState("sync", "bridge".equals(stage) ? "bridge_retry" : "retrying");
                int attempts = thread.optInt("liveSyncAttempts");
                String retry = attempts > 0 ? "（第 " + attempts + " 次重试）" : "";
                if ("bridge".equals(stage)) setConnecting("网关已连接 · 桌面实时桥未就绪");
                else if ("owner".equals(stage)) setConnecting("已连接电脑，正在重试定位桌面聊天" + retry + "…");
                else if ("follow".equals(stage)) setConnecting("已连接电脑，正在重试建立实时订阅" + retry + "…");
                else if ("snapshot".equals(stage)) setConnecting("已连接电脑，正在重试读取聊天状态" + liveSyncWaitSuffix(thread) + retry + "…");
                else setConnecting("已连接电脑，正在等待桌面实时状态" + retry + "…");
            } else if ("disconnected".equals(status)) {
                Diagnostics.recordState("sync", "disconnected");
                setConnecting("桌面实时连接中断，正在重连…");
            } else if ("bridge".equals(stage)) {
                Diagnostics.recordState("sync", "waiting_live");
                setConnecting("网关已连接，正在初始化桌面实时桥…");
            } else if ("owner".equals(stage)) {
                Diagnostics.recordState("sync", "locating_chat");
                setConnecting("已连接电脑，正在定位所选桌面聊天…");
            } else if ("follow".equals(stage)) {
                Diagnostics.recordState("sync", "subscribing");
                setConnecting("已定位聊天，正在建立桌面实时订阅…");
            } else if ("snapshot".equals(stage)) {
                Diagnostics.recordState("sync", "waiting_snapshot");
                setConnecting("实时订阅已建立，正在等待桌面聊天状态快照" + liveSyncWaitSuffix(thread) + "…");
            } else if (!historyReady(thread)) {
                Diagnostics.recordState("sync", "syncing_history");
                setConnecting("已连接电脑，正在同步所选聊天历史…");
            } else {
                Diagnostics.recordState("sync", "waiting_live");
                setConnecting("历史记录已同步，正在等待桌面实时状态…");
            }
        }
    }
    private void saveHistory(){
        AsyncHistorySnapshotWriter writer=historyWriter;
        if(writer!=null)writer.request();
    }
    private String historySnapshot() throws Exception {
        JSONObject state;
        synchronized(stateLock){
            if(latest==null)return null;
            // Nested rows are replaced on update. Only top-level fields change in place.
            state = MobileState.copyFields(latest);
            state.remove("workspaceGrant");
        }
        String snapshot=state.toString();
        if(snapshot==null)throw new Exception("历史快照正在变化");
        return snapshot;
    }
    private void createHistoryWriter(){
        historyWriter=new AsyncHistorySnapshotWriter(cacheWorker,this::historySnapshot,snapshot->cache.save(snapshot),error->{
            cacheFailure=error==null?"":error.getClass().getSimpleName();
            syncConnectedMessage();
            if(!stopped)broadcast();
        });
    }
    static boolean reloadSavedConnectionForAction(String action) {
        return "refresh".equals(action)
            || "switch-address".equals(action)
            || ACTION_RESUME_NETWORK.equals(action);
    }
    private final ExecutorService catalogWorker=Executors.newSingleThreadExecutor();
    private final java.util.concurrent.atomic.AtomicBoolean catalogLoading=new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicBoolean catalogRefreshPending=new java.util.concurrent.atomic.AtomicBoolean();
    private volatile JSONArray catalogRows=new JSONArray();
    private volatile boolean catalogSynced;
    private volatile long catalogFetchedAt;
    private volatile long catalogRefreshDelay = 30000;
    private volatile long catalogRevision;
    private volatile RemoteApi catalogApi;
    private volatile SessionReload reload;
    private volatile long lastFailover;
    private volatile long checkedLanEpoch = -1;
    private volatile long foregroundSyncedEpoch=-1;private volatile String foregroundSyncedSelection="";
    private final Object stateLock=new Object();
    private ChatNotifications notifications;
    private boolean connectionAnnounced;
    private final ExecutorService worker = Executors.newFixedThreadPool(2);
    private final android.os.Handler networkHandler=new android.os.Handler(android.os.Looper.getMainLooper());
    private volatile long networkChangedAt;
    private volatile boolean defaultNetworkLost;
    private final Runnable networkChanged = () -> {
        if (!started || stopped) return;
        // VPN replacement can leave the saved desktop address unchanged.
        if(liveSync!=null)liveSync.routeChanged();
        // The old socket may still be usable on a split tunnel. Expedite only on a replacement.
        if (!defaultNetworkLost) wakeSync(networkChangedAt);
    };
    private android.net.ConnectivityManager.NetworkCallback networkCallback;
    @Override public void onCreate(){
        super.onCreate();
        active = this;
        try{
            networkCallback=new android.net.ConnectivityManager.NetworkCallback(){
                private boolean first=true;
                private android.net.Network current;
                private android.net.LinkProperties previous;
                private void wake() {
                    networkChangedAt = SystemClock.elapsedRealtime();
                    checkedLanEpoch = -1;
                    syncRecovery.networkChanged(networkChangedAt);
                    networkHandler.removeCallbacks(networkChanged);
                    networkHandler.postDelayed(networkChanged, 350);
                }
                @Override public void onAvailable(android.net.Network network){
                    if (network.equals(current)) return;
                    current = network;
                    defaultNetworkLost = false;
                    previous = null;
                    if (!first || phase == ConnectionPhase.ERROR || phase == ConnectionPhase.WAITING || syncFailures > 0) wake();
                    first=false;
                }
                @Override public void onLost(android.net.Network network){
                    if (network.equals(current)) { current = null; previous = null; defaultNetworkLost = true; wake(); }
                }
                @Override public void onLinkPropertiesChanged(android.net.Network network,android.net.LinkProperties properties){
                    if (!network.equals(current)) return;
                    if (previous != null && (!java.util.Objects.equals(previous.getInterfaceName(), properties.getInterfaceName())
                            || !SessionRecovery.sameEntries(previous.getLinkAddresses(), properties.getLinkAddresses())
                            || !SessionRecovery.sameEntries(previous.getRoutes(), properties.getRoutes())
                            || !previous.getDnsServers().equals(properties.getDnsServers()))) wake();
                    previous = properties;
                }
            };
            getSystemService(android.net.ConnectivityManager.class).registerDefaultNetworkCallback(networkCallback);
        }catch(Exception unavailable){networkCallback=null;}
    }
    @Override public IBinder onBind(Intent intent) { return null; }
    @Override public int onStartCommand(Intent intent, int flags, int id) {
        if (stopped || intent == null || "stop".equals(intent.getAction())) { stopped = true; stopSelf(); return START_NOT_STICKY; }
        try {
            long beforeRefresh=refreshVersion;
            boolean initialStart = !started;
            boolean manualSwitch = "switch-address".equals(intent.getAction());
            boolean automaticSwitch = manualSwitch && intent.getBooleanExtra("automatic", false);
            boolean renewedAuthorization = false;
            boolean refresh = "refresh".equals(intent.getAction());
            boolean foregroundWake = ACTION_FOREGROUND.equals(intent.getAction());
            boolean resumeNetwork = ACTION_RESUME_NETWORK.equals(intent.getAction());
            if (started && foregroundWake && (!foreground || !canWake())) return START_NOT_STICKY;
            if (automaticSwitch && started) {
                String mode = savedMode();
                if (syncRecovery.blocked() || PairingCoordinator.busy() || !mode.equals(intent.getStringExtra("networkMode"))
                        || (!"lan".equals(mode) && !NetworkSettings.canRestore(this, mode))) return START_NOT_STICKY;
            }
            // Activity recreation is a hint, not a request to replace a verified session.
            boolean recheckSaved = started && (intent.getAction() == null || (foregroundWake
                    && restartOnForeground(phase, intent.getBooleanExtra("reopened", false))))
                && !PairingCoordinator.busy() && !api.hasActiveUploads() && !connectionStore.hasUnchangedSnapshot();
            if (resumeNetwork) verifiedEasyTier = -1;
            if (manualSwitch && "easytier".equals(intent.getStringExtra("networkMode"))
                    && EasyTierVpnService.isReady()) verifiedEasyTier = EasyTierVpnService.interfaceVersion();
            if (manualSwitch || resumeNetwork) recovery.clearHandover();
            if(started && (recheckSaved || reloadSavedConnectionForAction(intent.getAction()))) {
                JSONObject saved=connectionStore.load();
                if(saved==null || !api.fingerprint.equals(saved.optString("fingerprint")))throw new Exception("切换地址需要相同电脑身份");
                if(refresh || manualSwitch || resumeNetwork || !ConnectionProfile.matches(saved,api.address,api.fingerprint,api.token)){
                    renewedAuthorization = recheckSaved && !api.token.equals(saved.optString("token"));
                    if (recheckSaved && syncRecovery.blocked() && !renewedAuthorization) return START_NOT_STICKY;
                    RemoteApi replacement=new RemoteApi(saved.getString("address"),saved.getString("fingerprint"),saved.getString("token"));
                    replaceRoute(replacement,manualSwitch||resumeNetwork);
                    synchronized (stateLock) { latest = MobileState.offline(latest); }
                    syncWait.reset();
                    refreshVersion++;
                    catalogSynced=false;
                    catalogFetchedAt=0;
                    if (manualSwitch) connectionAnnounced=false;
                    phase=ConnectionPhase.CONNECTING;
                    message="正在连接电脑…";
                    broadcast();
                }
                if (manualSwitch && !automaticSwitch && "lan".equals(intent.getStringExtra("networkMode"))) {
                    EasyTierVpnService.disconnect(this);
                    NatPierceVpnService.disconnect(this);
                }
            }
            if (!started) {
                connectionStore = new SecureSession(this);
                JSONObject connection = connectionStore.load(); if (connection == null) { stopSelf(); return START_NOT_STICKY; }
                api = new RemoteApi(connection.getString("address"), connection.getString("fingerprint"), connection.getString("token"));
                if (usage != null && !api.fingerprint.equals(usage.optString("computer"))) usage = null;
                cache = new HistoryCache(this, api.fingerprint);
                latest = new JSONObject().put("computer", api.fingerprint).put("online", false);
                notifications = new ChatNotifications(this, api.fingerprint);
                if (Build.VERSION.SDK_INT >= 34) startForeground(8, notifications.background(), ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING);
                else startForeground(8, notifications.background());
                started = true;
                liveSync = LiveSyncBridge.startForSession(getString(R.string.live_sync_certificate), () -> api);
                if(liveSync==null)Diagnostics.recordEvent("obsidian.bridge_unavailable");
                phase = ConnectionPhase.CONNECTING;
                message = "正在连接电脑…";
                connectionAnnounced = false;
                broadcast();
            }
            if (ACTION_THREAD_CREATED.equals(intent.getAction())) {
                String createdId = intent.getStringExtra("createdThreadId");
                String createdName = intent.getStringExtra("name");
                String baseId = intent.getStringExtra("baseThreadId");
                long request = ++selectionRequest;
                long startedAt = SystemClock.elapsedRealtime();
                worker.execute(() -> {
                    try {
                        synchronized (stateLock) {
                            if (!stopped && request == selectionRequest && latest != null && createdId != null && !createdId.isEmpty()) {
                                latest = MobileState.addCreatedThread(latest, createdId, createdName, baseId);
                                JSONArray updatedCatalog = latest.optJSONArray("catalog");
                                if (updatedCatalog != null) catalogRows = updatedCatalog;
                                selection = createdId;
                                recoveredSelectionFrom = "";
                                usageFetchedAt = 0;
                                syncWait.reset();
                                // Publish the new selection before waking the long poll.
                                synchronized (pollLock) {
                                    createdEpoch = ++refreshVersion;
                                    cancelReads();
                                }
                            } else {
                                return;
                            }
                        }
                        saveHistory();
                        broadcast();
                    } catch (Exception error) {
                        cacheFailure=error.getClass().getSimpleName();
                        syncConnectedMessage();
                        broadcast();
                    } finally {
                        Diagnostics.recordPhase("chat.create.sync", SystemClock.elapsedRealtime() - startedAt);
                        if (initialStart && !stopped) worker.execute(this::poll);
                    }
                });
                return START_NOT_STICKY;
            }
            if (intent.hasExtra("threadId")) {
                selectionRequest++;
                synchronized (stateLock) {
                    if (!intent.getStringExtra("threadId").equals(selection)) {
                        selection = intent.getStringExtra("threadId");recoveredSelectionFrom=""; refreshVersion++; syncWait.reset(); usageFetchedAt = 0;
                        if (!syncRecovery.blocked()) setConnecting("正在同步所选聊天…");
                        if(latest!=null)latest.put("selectedThreadId",selection);
                    }
                }
            }
            if (ACTION_RECHECK_SELECTION.equals(intent.getAction())) {
                if (beforeRefresh == refreshVersion) refreshVersion++;
                catalogFetchedAt = 0;
            } else if (ACTION_ARCHIVE.equals(intent.getAction())) {
                archive(intent.getStringExtra("computer"), intent.getStringExtra("archiveId"));
            } else if (ACTION_THREAD_REMOVED.equals(intent.getAction())) {
                removeThread(intent.getStringExtra("removedThreadId"));
            } else if (ACTION_THREAD_RENAMED.equals(intent.getAction())) {
                String renamedId = intent.getStringExtra("renamedThreadId");
                String nextName = intent.getStringExtra("name");
                synchronized (stateLock) {
                    if (latest != null) {
                        catalogRevision++;
                        latest = MobileState.renameThread(latest, renamedId, nextName);
                        JSONArray updatedCatalog = latest.optJSONArray("catalog");
                        if (updatedCatalog != null) catalogRows = updatedCatalog;
                    }
                }
                catalogFetchedAt = 0;
                saveHistory();
                broadcast();
                if (api != null && !stopped) refreshCatalog(api, refreshVersion);
            } else if (ACTION_REFRESH_CATALOG.equals(intent.getAction())) {
                if (catalogLoading.get()) catalogRefreshPending.set(true);
                catalogFetchedAt = 0;
                if (api != null && !stopped) refreshCatalog(api, refreshVersion);
            } else if ("refresh-usage".equals(intent.getAction())) {
                usageFetchedAt = 0;
                if (api != null && !stopped) refreshUsage(api);
            }
            if (manualSwitch || refresh || resumeNetwork || renewedAuthorization) {
                if (!automaticSwitch) {
                    syncRecovery.manualRetry();
                    recovery.reset();
                    syncFailures=0;
                    tunnelWaitStarted = 0;
                    awaitingTunnel = false;
                }
                usageFetchedAt = 0;
                setConnecting(manualSwitch ? "电脑验证通过，正在同步会话…" : resumeNetwork ? "正在恢复网络并同步会话…" : "正在同步会话…");
            }
            if (beforeRefresh!=refreshVersion) cancelReads();
            else if (!initialStart && foregroundWake) wakeSync(SessionRecovery.FOREGROUND);
            if (initialStart) worker.execute(this::poll);
            if ("approval".equals(intent.getAction())) {
                String payload = intent.getStringExtra("command");
                worker.execute(() -> {
                    try {
                        JSONObject command = new JSONObject(payload);
                        String key = UUID.nameUUIDFromBytes((api.fingerprint + payload).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
                        api.call("POST", "/v1/command", command, key); message = "审批已提交，等待电脑状态确认";
                    } catch (Exception error) {
                        message = ConnectionFailure.commandUnconfirmed(error) ? "审批尚未确认，请打开聊天核对状态。"
                            : "审批未提交：" + ConnectionFailure.describe(error);
                    }
                    broadcast();
                });
            }
        } catch (Exception error) { phase = ConnectionPhase.ERROR; message = "后台同步启动失败："+ConnectionFailure.describe(error);broadcast();stopSelf(); }
        return START_NOT_STICKY;
    }
    private void broadcast() { sendBroadcast(new Intent(UPDATE).setPackage(getPackageName())); }
    static boolean restartOnForeground(ConnectionPhase phase, boolean reopened) {
        return phase == ConnectionPhase.ERROR || phase == ConnectionPhase.WAITING
            || (reopened && (phase == ConnectionPhase.CONNECTING || phase == ConnectionPhase.IDLE));
    }
    static boolean automaticRecoveryBlocked() {
        SessionService session = active;
        if (session == null || !session.started) return false;
        long now = SystemClock.elapsedRealtime();
        return session.stopped || phase == ConnectionPhase.PAUSED || session.syncRecovery.blocked()
            || session.syncRecovery.remaining(now) > 0 || session.recovery.delayingRestore(now)
            || PairingCoordinator.busy() || session.api.hasActiveUploads();
    }
    // Only report evidence for the caller's verified session. The service does not choose a route.
    static SmartRoutePolicy.Link smartRouteLink(RemoteApi client) {
        SessionService session = active;
        if (!foreground || session == null || !session.started || client == null || automaticRecoveryBlocked())
            return SmartRoutePolicy.Link.BLOCKED;
        RemoteApi owner = session.api;
        long epoch = session.refreshVersion;
        if (!owner.address.equals(client.address) || !owner.fingerprint.equals(client.fingerprint)
                || owner.token == null || owner.token.isEmpty() || !owner.token.equals(client.token))
            return SmartRoutePolicy.Link.BLOCKED;
        SmartRoutePolicy.Link result = SmartRoutePolicy.Link.BLOCKED;
        if (session.syncFailures == 0 && phase == ConnectionPhase.CONNECTED
                && session.syncRecovery.recent(epoch, SystemClock.elapsedRealtime())) {
            result = SmartRoutePolicy.Link.HEALTHY;
        } else if (session.syncFailures >= 2 && session.syncRecovery.transportLost(epoch)
                && (!"lan".equals(session.savedMode()) || session.checkedLanEpoch == epoch)) {
            result = SmartRoutePolicy.Link.TRANSPORT_LOST;
        } else if (session.syncFailures >= 2 && session.syncRecovery.mayFinishProbe(epoch)) {
            result = SmartRoutePolicy.Link.PROBE_ONLY;
        }
        return foreground && session == active && !session.stopped && owner == session.api && epoch == session.refreshVersion
            ? result : SmartRoutePolicy.Link.BLOCKED;
    }
    static void easyTierReady() {
        SessionService session = active;
        if (session != null && "easytier".equals(session.savedMode())) session.wakeSync(SystemClock.elapsedRealtime());
    }
    static void vpnInterrupted(String mode) {
        SessionService session = active;
        if (session == null) return;
        session.networkHandler.post(() -> {
            if (session != active || !session.started || session.stopped || session.syncRecovery.blocked()
                    || !NetworkSettings.canRestore(session, mode)) return;
            session.recovery.interrupted(mode, SystemClock.elapsedRealtime());
            session.tunnelWaitStarted = 0;
            session.awaitingTunnel = false;
            if (session.liveSync != null) session.liveSync.routeChanged();
            // Invalidate stale reads once. The existing poll loop owns all subsequent retries.
            session.refreshVersion++;
            session.cancelReads();
        });
    }

    private void archive(String computer, String id) {
        RemoteApi owner = api;
        if (!owner.fingerprint.equals(computer) || latest == null || !latest.optBoolean("online")) {
            android.widget.Toast.makeText(this, "请先连接电脑", android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        if (!archives.begin(computer, id)) return;
        broadcast();
        archiveWorker.execute(() -> {
            RemoteApi channel = owner.readChannel();
            Exception failure = null;
            try {
                channel.call("POST", "/v1/threads/archive", new JSONObject().put("threadId", id), UUID.randomUUID().toString());
            } catch (Exception error) {
                failure = error;
            } finally {
                channel.cancel();
            }
            Exception result = failure;
            networkHandler.post(() -> {
                if (stopped) return;
                archives.finish(id);
                if (!api.fingerprint.equals(computer)) return;
                String notice;
                if (result == null) {
                    try {
                        removeThread(id);
                        notice = "已归档";
                    } catch (Exception error) {
                        notice = "已归档，正在刷新会话列表";
                        catalogFetchedAt = 0;
                        broadcast();
                    }
                } else {
                    notice = result instanceof RemoteApi.ApiException
                        ? "归档失败：" + result.getMessage() : "归档结果未确认，正在刷新会话列表";
                    broadcast();
                    catalogFetchedAt = 0;
                    refreshCatalog(api, refreshVersion);
                }
                android.widget.Toast.makeText(this, notice, android.widget.Toast.LENGTH_SHORT).show();
            });
        });
    }

    private void removeThread(String id) throws Exception {
        if (id == null || id.isEmpty()) return;
        boolean switched;
        synchronized (stateLock) {
            catalogRevision++;
            latest = MobileState.removeThread(latest, id);
            if (latest == null) return;
            JSONArray updatedCatalog = latest.optJSONArray("catalog");
            if (updatedCatalog != null) catalogRows = updatedCatalog;
            switched = id.equals(selection);
            if (switched) {
                selection = latest.optString("selectedThreadId");
                recoveredSelectionFrom = id;
                refreshVersion++;
                syncWait.reset();
            }
        }
        if (switched) cancelReads();
        catalogFetchedAt = 0;
        saveHistory();
        broadcast();
        if (api != null && !stopped) refreshCatalog(api, refreshVersion);
    }
    private final Object pollLock = new Object();
    private RemoteApi pollApi;
    private RemoteApi waitingPoll, interruptedPoll;
    private boolean waitingStream;
    private volatile long wakeGeneration;
    private final Runnable checkForegroundStream = () -> checkIdleRead(SessionRecovery.FOREGROUND, true);

    private boolean canWake() {
        return started && !stopped && !syncRecovery.blocked() && phase != ConnectionPhase.PAUSED
            && !PairingCoordinator.busy();
    }

    private void checkIdleRead(long networkChange, boolean recheck) {
        boolean onReturn = networkChange == SessionRecovery.FOREGROUND;
        if (!canWake() || (onReturn && !foreground)) return;
        synchronized (pollLock) {
            // Never retire selection, initial snapshot, verification or write channels here.
            if (waitingPoll == null || interruptedPoll == waitingPoll || (recheck && !waitingStream)) return;
            long delay = SessionRecovery.wakeDelay(waitingStream, SystemClock.elapsedRealtime(), syncRecovery.lastFrameAt(), networkChange);
            if (delay == 0) {
                interruptedPoll = waitingPoll;
                waitingPoll.retireReadChannel();
                Diagnostics.recordEvent(onReturn ? "sync.foreground" : "sync.route_changed");
            } else if (delay > 0 && !recheck) {
                // A recent heartbeat is good enough now, but don't wait for the 30s socket deadline if it was the last one.
                networkHandler.postDelayed(checkForegroundStream, delay);
            }
        }
    }

    private void wakeSync(long networkChange) {
        if (!canWake()) return;
        if (networkChange == SessionRecovery.FOREGROUND) networkHandler.removeCallbacks(checkForegroundStream);
        checkIdleRead(networkChange, false);
        synchronized (wakeLock) {
            // Even a rate-limited wake invalidates a route-loss probe on the previous network.
            wakeGeneration++;
            wakeLock.notifyAll();
        }
    }
    private RemoteApi rememberedLanApi;
    private void rememberConnectedLan(RemoteApi owner){
        if(rememberedLanApi==owner||!"lan".equals(NetworkSettings.preferences(this).getString("networkMode","lan")))return;
        synchronized (NetworkSettings.class) {
            if(stopped || owner!=api || !"lan".equals(NetworkSettings.preferences(this).getString("networkMode","lan")))return;
            try {
                SecureSession storage=new SecureSession(this);
                JSONObject saved=storage.load();
                if(!ConnectionProfile.matches(saved,owner.address,owner.fingerprint,owner.token))return;
                storage.save(NetworkSettings.verifiedProfile(saved,"lan","lan",owner.address));
                rememberedLanApi=owner;
            } catch(Exception ignored) {}
        }
    }
    private void cancelPoll(){
        RemoteApi previous;
        synchronized(pollLock){previous=pollApi;}
        if(previous!=null)previous.retireReadChannel();
    }
    // Commands and approvals have separate channels and must never be replayed.
    private void cancelReads() {
        networkHandler.removeCallbacks(checkForegroundStream);
        cancelPoll();
        SessionReload pending = reload;
        if (pending != null && !reloadCurrent(api, pending)) pending.frame.countDown();
        RemoteApi catalog = catalogApi, metrics = usageApi;
        if (catalog != null) catalog.retireReadChannel();
        if (metrics != null) metrics.retireReadChannel();
        synchronized (wakeLock) { wakeLock.notifyAll(); }
    }

    private void waitForRetry(long epoch, long millis, long wake, boolean backoff) {
        synchronized (wakeLock) {
            long deadline = SystemClock.elapsedRealtime() + millis;
            while (!stopped && epoch == refreshVersion) {
                long now = SystemClock.elapsedRealtime();
                if (now >= deadline) return;
                if (wake != wakeGeneration) {
                    if (!backoff || syncRecovery.expedite(now, millis)) return;
                    wake = wakeGeneration;
                }
                try { wakeLock.wait(deadline - now); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return; }
            }
        }
    }

    private boolean awaitRetryWindow() {
        synchronized (wakeLock) {
            while (!stopped) {
                long delay = syncRecovery.remaining(SystemClock.elapsedRealtime());
                if (syncRecovery.blocked()) delay = 0; // Only an explicit retry can release this wait.
                else if (delay == 0) return true;
                try { wakeLock.wait(delay); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return false; }
            }
            return false;
        }
    }

    private String savedMode() {
        return NetworkSettings.preferences(this).getString("networkMode", "lan");
    }

    private boolean wantsTunnel(String mode) {
        return foreground || (waitingOnNatPiercePage && "natpierce".equals(mode))
            || (liveSync != null && liveSync.recentDemand(System.nanoTime()))
            || recovery.pending(mode);
    }

    private boolean canRebuild(RemoteApi owner, long epoch, String mode) {
        if (!wantsTunnel(mode)
                || stopped || owner != api || epoch != refreshVersion || PairingCoordinator.busy()
                || owner.hasActiveUploads() || !NetworkSettings.canRestore(this, mode)) return false;
        try {
            JSONObject saved = new SecureSession(this).load();
            if (!ConnectionProfile.matches(saved,owner.address,owner.fingerprint,owner.token)) return false;
            JSONObject config = new SecureSession(this,mode).load();
            if (config == null) return false;
            if ("natpierce".equals(mode) && NatPierceProfile.restoreTarget(config,saved).optString("target").isEmpty()) return false;
            return android.net.VpnService.prepare(this) == null;
        } catch (Exception unavailable) { return false; }
    }

    private boolean releaseTunnel(RemoteApi owner, long epoch, String mode) {
        return owner.rebuildWhenUploadsIdle(() -> {
            if (defaultNetworkLost || !canRebuild(owner, epoch, mode)) return false;
            boolean nat = "natpierce".equals(mode);
            if (nat && !NatPierceVpnService.isRestoring() && !NatPierceVpnService.verifiedAddress(owner.address)) return false;
            awaitingTunnel = true;
            if(liveSync!=null)liveSync.routeChanged();
            setConnecting("连接失败，正在断开旧连接…");
            if (nat) NatPierceVpnService.disconnect(this);
            else EasyTierVpnService.disconnect(this);
            tunnelWaitStarted = 0;
            return true;
        });
    }

    private boolean waitForNetwork(RemoteApi owner, ConnectionPhase next, String state, String reason) {
        owner.uploadNetworkReady();
        if (owner == api && !stopped && (phase != next || !reason.equals(message))) {
            Diagnostics.recordState("tunnel", state);
            phase = next;
            message = reason;
            broadcast();
        }
        return false;
    }

    // Poll worker only. A pending check has one wait, even when verifying a new interface or cooling down.
    private long networkCheckDelay;

    /** Only the poll worker initiates automatic VPN starts. Never overlap shutdown and startup. */
    private boolean networkReady(RemoteApi owner, long epoch) throws Exception {
        networkCheckDelay = foreground || waitingOnNatPiercePage ? 350 : 2000;
        String mode = savedMode();
        Diagnostics.recordState("network", mode);
        if ("lan".equals(mode)) {
            recovery.clearHandover();
            Diagnostics.recordState("tunnel", "direct");
            owner.uploadNetworkReady();
            awaitingTunnel = false;
            tunnelWaitStarted = 0;
            return true;
        }
        boolean nat = "natpierce".equals(mode);
        String name = nat ? "皎月连" : "EasyTier";
        if (!NetworkSettings.canRestore(this,mode)) {
            recovery.clearHandover();
            networkCheckDelay = 2000;
            return waitForNetwork(owner, ConnectionPhase.PAUSED, "paused", name + " 已暂停 · 点此连接");
        }
        if (nat ? NatPierceVpnService.releasing() : EasyTierVpnService.releasing()) {
            Diagnostics.recordState("tunnel", "releasing");
            setConnecting(!nat && EasyTierVpnService.status == EasyTierVpnService.Status.ERROR
                ? EasyTierVpnService.state : "正在释放旧连接…");
            return false;
        }
        long now = android.os.SystemClock.elapsedRealtime();
        boolean running = nat ? NatPierceVpnService.running : EasyTierVpnService.running;
        if (running) {
            if (nat ? NatPierceVpnService.connecting || !NatPierceVpnService.verifiedAddress(owner.address) : !EasyTierVpnService.isReady()) {
                if (tunnelWaitStarted == 0) tunnelWaitStarted = now;
                Diagnostics.recordState("tunnel", "starting");
                String progress = nat ? NatPierceVpnService.state : EasyTierVpnService.state;
                setConnecting(awaitingTunnel ? progress + " · " + recovery.attempts() + "/" + ReconnectPolicy.LIMIT : progress);
                if (nat && NatPierceVpnService.isRestoring() && NatPierceVpnService.connecting && now - tunnelWaitStarted > 45000) {
                    releaseTunnel(owner,epoch,mode);
                }
                return false;
            }
            tunnelWaitStarted = 0;
            awaitingTunnel = false;
            recovery.clearHandover();
            if (!nat && verifiedEasyTier != EasyTierVpnService.interfaceVersion()) {
                long version = EasyTierVpnService.interfaceVersion();
                setConnecting("正在通过 EasyTier 验证电脑…");
                JSONObject config = new SecureSession(this, "easytier").load();
                String address = config == null ? owner.address : NetworkSettings.easyTierTarget(config, owner.address);
                if (!EasyTierVpnService.ownsAddress(address)) {
                    return waitForNetwork(owner, ConnectionPhase.ERROR, "invalid_target", "请检查 EasyTier 电脑地址和虚拟子网");
                }
                RemoteApi candidate = address.equals(owner.address) ? owner.readChannel()
                    : new RemoteApi(address, owner.fingerprint, owner.token);
                synchronized (pollLock) {
                    if (stopped || owner != api || epoch != refreshVersion) return false;
                    pollApi = candidate;
                }
                try {
                    DirectConnection.verifyEasyTier(candidate);
                } catch (Exception error) {
                    long age = EasyTierVpnService.interfaceAgeMs();
                    if (stopped || owner != api || epoch != refreshVersion || !EasyTierVpnService.isReady()
                            || version != EasyTierVpnService.interfaceVersion()) return false;
                    if (!ReconnectPolicy.waitForEasyTier(error, age)) throw error;
                    Diagnostics.recordState("tunnel", "retrying");
                    setConnecting("正在等待 EasyTier 连接电脑，已等 " + age / 1000 + " 秒");
                    networkCheckDelay = Math.max(networkCheckDelay, 750);
                    return false;
                } finally {
                    synchronized (pollLock) { if (pollApi == candidate) pollApi = null; }
                }
                synchronized (NetworkSettings.class) {
                    if (stopped || owner != api || epoch != refreshVersion || version != EasyTierVpnService.interfaceVersion()
                            || !EasyTierVpnService.ownsAddress(address) || !NetworkSettings.canRestore(this, mode)) return false;
                    if (!address.equals(owner.address)) {
                        NetworkSettings.saveVerified(this, owner, candidate, mode);
                        replaceRoute(candidate, true);
                        refreshVersion++;
                        broadcast();
                    }
                    verifiedEasyTier = version;
                }
                setConnecting("电脑验证通过，正在同步会话…");
                if (owner != api) return false;
            }
            Diagnostics.recordState("tunnel", "ready");
            owner.uploadNetworkReady();
            return true;
        }
        // A saved virtual address can also be reached through an external VPN.
        JSONObject config = new SecureSession(this,mode).load();
        if (config == null || (nat && config.optString("target").isEmpty() && !config.has("verifiedTarget"))) {
            recovery.clearHandover();
            Diagnostics.recordState("tunnel", "external");
            owner.uploadNetworkReady();
            return true;
        }
        if (PairingCoordinator.busy()) return false;
        boolean visible = foreground || (nat && waitingOnNatPiercePage);
        boolean handover = recovery.pending(mode);
        boolean demand = handover || (liveSync != null && liveSync.recentDemand(System.nanoTime()));
        if (!visible && !demand) return waitForNetwork(owner, ConnectionPhase.WAITING, "waiting_demand", name + " 已断开 · 等待同步请求");
        if (recovery.settling(mode, now) || !NetworkSettings.availableForVpn(this, visible, demand)) {
            return waitForNetwork(owner, ConnectionPhase.WAITING, "waiting_network_or_vpn", name + " 等待网络恢复或其他 VPN 断开");
        }
        long cooldown = recovery.cooldownRemaining(now);
        if (cooldown > 0) {
            networkCheckDelay = cooldown;
            return waitForNetwork(owner, ConnectionPhase.ERROR, "cooldown", name + " 多次连接未成功，" + (cooldown + 999) / 1000 + " 秒后重新检查");
        }
        if (!canRebuild(owner,epoch,mode)) {
            return waitForNetwork(owner, ConnectionPhase.WAITING, "waiting_permission_or_config", "等待" + name + "配置或 VPN 授权");
        }
        if (!recovery.claim(now)) {
            String reason = nat ? NatPierceVpnService.state : "";
            if (reason.isEmpty() || "未连接".equals(reason) || "已断开".equals(reason)) reason = name + "连接中断";
            return waitForNetwork(owner, ConnectionPhase.WAITING, "retrying", reason + "，等待自动重连…");
        }
        setConnecting(awaitingTunnel ? "正在重新建立" + name + "连接…" : "正在连接" + name + "…");
        awaitingTunnel = true;
        tunnelWaitStarted = now;
        Class<?> service = nat ? NatPierceVpnService.class : EasyTierVpnService.class;
        try {
            startForegroundService(new Intent(this,service).setAction("restore"));
            Diagnostics.recordEvent(visible || handover ? "sync.vpn_restore" : "obsidian.vpn_restore");
        } catch (IllegalStateException | SecurityException restricted) {
            awaitingTunnel = false;
            tunnelWaitStarted = 0;
            Diagnostics.recordEvent("sync.vpn_start_restricted");
            return waitForNetwork(owner, ConnectionPhase.ERROR, "restricted", "系统限制启动 " + name + " · 请返回 Codex LAN");
        }
        return false;
    }
    private boolean selectedSynchronized(){
        if(phase!=ConnectionPhase.CONNECTED||foregroundSyncedEpoch!=refreshVersion||!foregroundSyncedSelection.equals(selection))return false;
        JSONArray threads=latest==null?null:latest.optJSONArray("threads");if(threads==null||selection==null||selection.isEmpty())return false;
        for(int i=0;i<threads.length();i++){JSONObject row=threads.optJSONObject(i);if(row!=null&&selection.equals(row.optString("id")))return historyReady(row);}return false;
    }
    private boolean canRecoverLan(RemoteApi owner, long epoch) {
        return !stopped && owner == api && epoch == refreshVersion && !Thread.currentThread().isInterrupted()
            && !owner.hasActiveUploads() && !PairingCoordinator.busy()
            && "lan".equals(NetworkSettings.preferences(this).getString("networkMode", "lan"));
    }
    private boolean tryRememberedAddress(RemoteApi owner, long epoch, long networkAtStart) {
        long now = android.os.SystemClock.elapsedRealtime();
        if (networkAtStart != networkChangedAt || !ReconnectPolicy.shouldFindLan(syncFailures,foreground,now,lastFailover)
                || !canRecoverLan(owner, epoch)) return false;
        checkedLanEpoch = -1;
        lastFailover = now;
        try {
            JSONObject saved = new SecureSession(this).load();
            if (!ConnectionProfile.matches(saved, owner.address, owner.fingerprint, owner.token)) return false;
            RemoteApi candidate = LanRecovery.find(this, owner, ConnectionHistory.addresses(saved), owner.address,
                () -> networkAtStart == networkChangedAt && canRecoverLan(owner,epoch));
            if (candidate == null) {
                if (networkAtStart == networkChangedAt && canRecoverLan(owner, epoch)) checkedLanEpoch = epoch;
                return false;
            }
            synchronized (NetworkSettings.class) {
                if (networkAtStart != networkChangedAt || !canRecoverLan(owner, epoch)
                        || !LanRecovery.outsideTunnel(candidate.address)) return false;
                NetworkSettings.saveVerified(this, owner, candidate, "lan");
                replaceRoute(candidate);
                refreshVersion++;
            }
            cancelReads();
            synchronized (stateLock) { latest = MobileState.offline(latest); }
            setConnecting("已找回局域网电脑，正在同步…");
            return true;
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
        } catch (Exception ignored) {}
        return false;
    }
    static String reloadChats(RemoteApi client, String target) {
        SessionService service = active;
        if (service == null || !service.canWake() || client == null) return "请先连接电脑";
        RemoteApi owner = service.api;
        SessionReload request;
        synchronized (service.stateLock) {
            if (latest == null || !latest.optBoolean("online") || owner != service.api
                    || !owner.fingerprint.equals(client.fingerprint) || !owner.token.equals(client.token)
                    || !owner.fingerprint.equals(latest.optString("computer"))) return "请先连接原来的电脑";
            if (service.reload != null) return "正在重新加载会话，请稍候";
            if (!target.isEmpty() && !MobileState.catalogContains(service.catalogRows, target)
                    && !service.selection.equals(target)) return "会话已变化，请重新打开会话列表";
            request = new SessionReload(target, service.selection, service.refreshVersion, ++service.catalogRevision);
            service.reload = request;
        }
        RemoteApi old = service.catalogApi;
        if (old != null) old.retireReadChannel();
        service.catalogWorker.execute(() -> service.runReload(owner, request));
        return target.isEmpty() ? "正在重新加载全部会话…" : "正在重新加载此会话…";
    }

    private boolean reloadCurrent(RemoteApi owner, SessionReload request) {
        return !stopped && api == owner && !syncRecovery.blocked() && latest != null && latest.optBoolean("online")
            && reload == request && request.current(refreshVersion, catalogRevision, selection);
    }

    private void runReload(RemoteApi owner, SessionReload request) {
        RemoteApi channel = owner.readChannel();
        catalogApi = channel;
        String notice = "会话已变化，重新加载已结束";
        try {
            if (!reloadCurrent(owner, request)) return;
            JSONObject response = channel.reload(request.catalogPath(), 60000);
            java.util.Map<String, Integer> previews;
            synchronized (stateLock) {
                if (!reloadCurrent(owner, request)) return;
                synchronized (pollLock) {
                    boolean switched = applyCatalog(response);
                    request.selected = selection;
                    previews = request.previews(response, latest);
                    if (switched) request.reselect = true;
                    else if (request.awaitingFrame) refreshVersion++;
                    request.epoch = refreshVersion;
                    if (switched || request.awaitingFrame) cancelPoll();
                }
                catalogRefreshDelay = 30000;
                catalogFetchedAt = SystemClock.elapsedRealtime();
            }
            synchronized (wakeLock) { wakeLock.notifyAll(); }
            saveHistory();
            broadcast();
            // Only one background body at a time. The ordinary stream stays
            // live while the desktop and cached previews are being reread.
            int fetched = 0;
            for (java.util.Map.Entry<String, Integer> preview : previews.entrySet()) {
                if (!reloadCurrent(owner, request)) return;
                String id = preview.getKey();
                try {
                    String path = "/v1/history?threadId=" + java.net.URLEncoder.encode(id,"UTF-8") + "&limit=" + preview.getValue();
                    JSONObject history = channel.reload(path, 20000).getJSONObject("thread");
                    if (!id.equals(history.opt("id")) || history.optJSONArray("turns") == null)
                        throw new org.json.JSONException("会话历史不匹配");
                    synchronized (stateLock) {
                        if (!reloadCurrent(owner, request)) return;
                        latest = MobileState.mergeHistory(latest, history, true);
                    }
                    if (++fetched % 10 == 0) broadcast();
                } catch (RemoteApi.ApiException error) {
                    if (error.status == 401 || error.status == 403 || error.status == 429) throw error;
                    request.failed.add(id);
                } catch (org.json.JSONException invalid) {
                    request.failed.add(id);
                }
            }
            if (request.awaitingFrame && !request.frame.await(15, java.util.concurrent.TimeUnit.SECONDS))
                request.failed.add(request.selected);
            if (!reloadCurrent(owner, request)) return;
            if (!request.failed.isEmpty()) {
                notice = request.target.isEmpty() ? "已更新列表，" + request.failed.size() + " 个会话未完整加载" : "此会话未完整加载，请稍后重试";
            } else if (request.legacy) {
                notice = "已重新同步，电脑插件更新生效后可强制回读";
            } else {
                notice = request.target.isEmpty() ? "已重新加载全部会话" : "已重新加载此会话";
            }
        } catch (Exception error) {
            notice = error instanceof RemoteApi.ApiException ? "重新加载失败：" + error.getMessage() : "重新加载失败，请检查电脑连接";
        } finally {
            channel.cancel();
            catalogApi = null;
            reload = null;
            String result = notice;
            networkHandler.post(() -> {
                if (stopped || owner != api) return;
                saveHistory();
                broadcast();
                android.widget.Toast.makeText(this, result, android.widget.Toast.LENGTH_SHORT).show();
                if (catalogRefreshPending.getAndSet(false)) catalogFetchedAt = 0;
                refreshCatalog(owner, refreshVersion);
            });
        }
    }

    // Caller holds stateLock and has checked the route and catalog generation.
    private boolean applyCatalog(JSONObject response) throws Exception {
        JSONArray rows = response.getJSONArray("threads");
        latest = MobileState.applyCatalog(latest, response);
        catalogSynced = true;
        catalogRows = rows;
        if (!selection.isEmpty() && !MobileState.catalogContains(rows, selection)) {
            recoveredSelectionFrom = selection;
            selection = latest.optString("selectedThreadId");
        } else if (selection.isEmpty() && rows.length() > 0) {
            selection = rows.getJSONObject(0).getString("id");
            latest.put("selectedThreadId", selection);
        } else return false;
        refreshVersion++;
        return true;
    }

    private static final int MAX_PREFETCH_THREADS = 40;
    private void refreshCatalog(RemoteApi owner,long epoch){
        long revision = catalogRevision;
        if(stopped || reload != null || syncRecovery.blocked() || syncRecovery.remaining(SystemClock.elapsedRealtime()) > 0
                || (catalogFetchedAt!=0&&SystemClock.elapsedRealtime()-catalogFetchedAt<catalogRefreshDelay)||!catalogLoading.compareAndSet(false,true))return;
        if (owner == api && phase != ConnectionPhase.CONNECTED && latest != null && latest.optBoolean("online")) {
            setConnecting(catalogSynced ? "正在同步会话列表…" : "已连接电脑，正在同步会话列表…");
        }
        catalogWorker.execute(()->{RemoteApi channel=owner.readChannel();catalogApi=channel;
        boolean received = false;
        try{
            long catalogStarted = SystemClock.elapsedRealtime();
            JSONObject response;
            try {
                response = channel.call("GET","/v1/threads",null,null);
            } finally {
                Diagnostics.recordPhase("sync.catalog_fetch", SystemClock.elapsedRealtime() - catalogStarted);
            }
            JSONArray rows=response.getJSONArray("threads");
            if(!stopped&&owner==api&&epoch==refreshVersion){
                java.util.Map<String,JSONObject> cachedById=new java.util.HashMap<>();
                boolean switched=false;
                synchronized(stateLock){
                    if(stopped || syncRecovery.blocked() || owner != api || epoch != refreshVersion || revision != catalogRevision) return;
                    switched = applyCatalog(response);
                    received=true;
                    JSONArray chats=latest.optJSONArray("threads");
                    if(chats!=null)for(int j=0;j<chats.length();j++){JSONObject item=chats.optJSONObject(j);if(item!=null)cachedById.put(item.optString("id"),item);}
                }
                if(switched)cancelPoll();
                saveHistory();
                updatePhaseForState(latest);
                broadcast();
                int fetched=0,limit=Math.min(rows.length(),MAX_PREFETCH_THREADS);
                for(int i=0;i<limit&&!stopped&&!catalogRefreshPending.get()&&owner==api&&epoch==refreshVersion&&revision==catalogRevision&&selectedSynchronized();i++){
                    JSONObject row=rows.getJSONObject(i);String id=row.getString("id");JSONObject cached=cachedById.get(id);
                    if(cached!=null&&((id.equals(selection)&&cached.optBoolean("ready")&&!cached.optBoolean("historyPending"))
                        || (cached.optBoolean("historyReady")&&!cached.optBoolean("historyPending")
                        &&cached.optLong("historyUpdatedAt",-1)==row.optLong("updatedAt"))))continue;
                    try{
                        long historyStarted = SystemClock.elapsedRealtime();
                        JSONObject history;
                        try {
                            String historyPath = "/v1/history?threadId=" + java.net.URLEncoder.encode(id,"UTF-8")
                                + (id.equals(selection) ? "&limit=50" : "");
                            history = channel.call("GET",historyPath,null,null).getJSONObject("thread");
                        } finally {
                            Diagnostics.recordPhase("sync.history_fetch", SystemClock.elapsedRealtime() - historyStarted);
                        }
                        if(stopped||owner!=api||epoch!=refreshVersion)break;
                        synchronized(stateLock){
                            if(stopped||owner!=api||epoch!=refreshVersion||revision!=catalogRevision)break;
                            latest=MobileState.mergeHistory(latest,history).put("catalog",rows).put("catalogAuthoritative",true);
                        }
                        fetched++;
                        if(fetched%10==0){saveHistory();broadcast();}
                    }catch(Exception unavailable){if(unavailable.getMessage()!=null&&unavailable.getMessage().contains("不支持"))break;}
                }
                if(fetched>0&&!stopped&&owner==api){saveHistory();broadcast();}
            }
        } catch (Exception ignored) {
            // RemoteApi records the request failure. A missing catalog must not delay the next poll.
        } finally {
            boolean current = !stopped && owner == api && epoch == refreshVersion && revision == catalogRevision;
            if (current) {
                catalogRefreshDelay = received ? 30000 : 3000;
                catalogFetchedAt = SystemClock.elapsedRealtime();
            }
            channel.cancel();
            catalogApi = null;
            catalogLoading.set(false);
            // A workspace can finish registering while the previous catalog is still being prefetched.
            if (catalogRefreshPending.getAndSet(false)) networkHandler.post(() -> {
                if (!stopped && owner == api && latest != null && latest.optBoolean("online")) {
                    catalogFetchedAt = 0;
                    refreshCatalog(owner, refreshVersion);
                }
            });
            if (current && !received) networkHandler.postDelayed(() -> {
                if (!stopped && owner == api && epoch == refreshVersion && revision == catalogRevision
                        && latest != null && latest.optBoolean("online")) refreshCatalog(owner, epoch);
            }, catalogRefreshDelay);
        }});
    }
    private void restoreHistory() {
        long start = SystemClock.elapsedRealtime();
        try {
            JSONObject cached = MobileState.offline(cache.load());
            synchronized (stateLock) {
                // A launch from a notification or a newer selection takes priority.
                if (stopped || latest == null || latest.has("threads")) return;
                if (selection.isEmpty()) selection = cached.optString("selectedThreadId");
                latest = cached.put("computer", api.fingerprint).put("selectedThreadId", selection);
            }
            broadcast();
        } catch (Exception damaged) {
            if (!stopped) {
                message = "本地缓存读取失败，将重新同步电脑历史";
                broadcast();
            }
        } finally {
            Diagnostics.recordPhase("sync.restore_history", SystemClock.elapsedRealtime() - start);
        }
    }
    private void poll() {
        // Load once on the poll worker, before any snapshot can replace the cache.
        restoreHistory();
        if (stopped) return;
        createHistoryWriter();
        String version = "", opened = "", savedVersion = ""; long savedAt = 0, refreshed = refreshVersion;
        boolean verifySelection = false;
        RemoteApi stream = null, streamOwner = null;
        long streamRetryAt = 0, resumeAllowedAt = 0;
        JSONArray cachedCatalog=latest.optJSONArray("catalog");if(cachedCatalog!=null)catalogRows=cachedCatalog;
        while (!stopped && !Thread.currentThread().isInterrupted()) {
            if (!awaitRetryWindow()) break;
            long epoch=refreshVersion;String requestedSelection=selection;RemoteApi owner=api;
            long wake = wakeGeneration;
            long networkAtStart = networkChangedAt;
            boolean incremental = false;
            boolean offered = false;
            boolean readingStream = false;
            RemoteApi polling=null;
            try {
                if (stream != null && (streamOwner != owner || refreshed != epoch || version.isEmpty()
                        || !requestedSelection.equals(opened))) {
                    stream.retireReadChannel();
                    stream = null;
                }
                if (!networkReady(owner,epoch)) {
                    if (stream != null) { stream.retireReadChannel(); stream = null; }
                    syncWait.reset();
                    if (latest != null && latest.optBoolean("online")) {
                        synchronized (stateLock) { latest = MobileState.offline(latest); }
                        Diagnostics.recordState("sync", "offline");
                        broadcast();
                    }
                    // Only a stream can resume an unchanged baseline immediately.
                    // Old gateways would wait up to 20s before confirming the chat.
                    if (SystemClock.elapsedRealtime() < streamRetryAt) version = "";
                    verifySelection = !opened.isEmpty();
                    waitForRetry(epoch, networkCheckDelay, wake, false);
                    continue;
                }
                polling = stream != null ? stream : owner.readChannel();
                stream = null;
                synchronized(pollLock){
                    if (stopped || owner != api || epoch != refreshVersion) continue;
                    pollApi=polling;
                }
                String desired = requestedSelection == null ? "" : requestedSelection;
                SessionReload manual = reload;
                if (manual != null && (!manual.awaitingFrame || !manual.current(epoch, catalogRevision, desired))) manual = null;
                if (refreshed != epoch) {
                    refreshed = epoch;
                    version = "";
                    // A fresh state frame is sufficient for an existing watch.
                    // Re-select only if the gateway actually lost the selection.
                    verifySelection = manual != null && !manual.reselect;
                    opened = verifySelection ? desired : "";
                    if (manual == null) catalogFetchedAt = 0;
                }
                // /threads/new already selected the new chat. Check its first full snapshot before re-opening.
                boolean checkCreated = epoch == createdEpoch && !desired.isEmpty();
                if (checkCreated) createdEpoch = -1;
                if (!checkCreated && !desired.isEmpty() && !desired.equals(opened)) {
                    long selectStarted = SystemClock.elapsedRealtime();
                    try{polling.call("POST", "/v1/select", new JSONObject().put("threadId", desired), null, 4000, 12000);opened=desired;}
                    catch(RemoteApi.ApiException error){
                        if(error.status!=404&&error.status!=403)throw error;
                        JSONObject catalog = polling.call("GET","/v1/threads",null,null);
                        JSONArray available=catalog.getJSONArray("threads");
                        if(MobileState.pollObsolete(epoch,refreshVersion,requestedSelection,selection,owner==api))continue;
                        // Older plugins may report a deleted/out-of-scope saved chat as 403.
                        // Only recover when the server's authorized catalog no longer contains it.
                        if(MobileState.catalogContains(available,desired))throw error;
                        String replacement=MobileState.replacementSelection(available,desired);
                        synchronized (stateLock) {
                            if (stopped || MobileState.pollObsolete(epoch,refreshVersion,requestedSelection,selection,owner==api)) continue;
                            latest=MobileState.applyCatalog(latest,catalog).put("selectedThreadId",replacement)
                                .put("recoveredSelectionFrom",desired).put("online",true);
                            catalogSynced=true;catalogRows=available;recoveredSelectionFrom=desired;selection=replacement;
                            refreshVersion++;
                        }
                        saveHistory();broadcast();version="";opened="";continue;
                    } finally {
                        Diagnostics.recordPhase("sync.select_chat", SystemClock.elapsedRealtime() - selectStarted);
                    }
                    version = "";
                }
                if(MobileState.pollObsolete(epoch,refreshVersion,requestedSelection,selection,owner==api))continue;
                long statePollStarted = SystemClock.elapsedRealtime();
                JSONObject incoming;
                try {
                    incremental = !version.isEmpty();
                    readingStream = polling.streaming();
                    offered = !readingStream && SystemClock.elapsedRealtime() >= streamRetryAt;
                    synchronized (pollLock) {
                        if (incremental && !offered) {
                            waitingPoll = polling;
                            waitingStream = readingStream;
                        }
                    }
                    incoming = polling.readState(version, offered);
                    readingStream = false;
                    if (offered) {
                        if (polling.streaming()) Diagnostics.recordEvent("sync.stream_open");
                        else streamRetryAt = SystemClock.elapsedRealtime() + 300000;
                    }
                } finally {
                    synchronized (pollLock) {
                        if (waitingPoll == polling) waitingPoll = null;
                    }
                    Diagnostics.recordPhase("sync.state_poll", SystemClock.elapsedRealtime() - statePollStarted);
                }
                if(stopped || MobileState.pollObsolete(epoch,refreshVersion,requestedSelection,selection,owner==api))continue;
                if (incoming == null) {
                    Diagnostics.recordSyncHeartbeat();
                    syncRecovery.connected(epoch, SystemClock.elapsedRealtime());
                    refreshCatalog(owner, epoch);
                    refreshUsage(owner);
                    stream = polling;
                    streamOwner = owner;
                    continue;
                }
                if (checkCreated || (verifySelection && !desired.isEmpty() && desired.equals(opened))) {
                    verifySelection = false;
                    if (!MobileState.selectedSnapshot(incoming, desired)) {
                        version = ""; opened = "";
                        continue;
                    }
                    opened = desired;
                }
                String receivedVersion = String.valueOf(incoming.getLong("version"));
                JSONObject previous,merged;
                synchronized(stateLock){if(MobileState.pollObsolete(epoch,refreshVersion,requestedSelection,selection,owner==api))continue;previous=latest;merged=MobileState.merge(previous,incoming,manual!=null);
                    if(catalogSynced)merged=MobileState.pruneCatalog(merged,catalogRows);
                    else merged.put("catalog",catalogRows);
                    if((selection==null||selection.isEmpty())&&recoveredSelectionFrom.isEmpty()){JSONArray threads=merged.optJSONArray("threads");if(threads!=null&&threads.length()>0)selection=threads.getJSONObject(0).getString("id");}
                    if(previous!=null&&previous.has("canManageThreads"))merged.put("canManageThreads",previous.optBoolean("canManageThreads"));
                    merged.put("selectedThreadId",selection).put("recoveredSelectionFrom",recoveredSelectionFrom).put("online",true).put("computer",api.fingerprint);latest=merged;}
                version = receivedVersion;
                if (manual != null && MobileState.selectedSnapshot(incoming, desired)
                        && MobileState.terminalStatusReady(selectedThread(merged))) {
                    manual.awaitingFrame = false;
                    manual.frame.countDown();
                    saveHistory();
                    sendBroadcast(new Intent(UPDATE).setPackage(getPackageName())
                        .putExtra("computer", owner.fingerprint).putExtra("reloadedThreadId", desired));
                }
                if (historyReady(selectedThread(merged))) {
                    if (manual == null && (foregroundSyncedEpoch != epoch || !selection.equals(foregroundSyncedSelection))) catalogFetchedAt = 0;
                    foregroundSyncedEpoch = epoch;
                    foregroundSyncedSelection = selection;
                }
                recovery.reset();
                checkedLanEpoch = -1;
                syncRecovery.connected(epoch, SystemClock.elapsedRealtime());
                syncFailures = 0;
                Diagnostics.recordSyncFrame(polling.streaming(), incoming.optString("sync"));
                updatePhaseForState(merged);
                MobileState.Changes changes = MobileState.changes(previous, merged);
                notifications.update(changes.alerts, merged.optString("selectedThreadId"));
                rememberConnectedLan(owner);
                NatPierceVpnService.syncState(owner.address,true,"");
                if (changes.alerts.length() > 0 || (!version.equals(savedVersion) && System.currentTimeMillis() - savedAt > 2000)) {
                    saveHistory(); savedAt = System.currentTimeMillis(); savedVersion = version;
                }
                // One brief success notice per sync session; polling/reconnection never reposts it.
                if (phase == ConnectionPhase.CONNECTED && !connectionAnnounced) { connectionAnnounced = true; notifications.connected(); }
                if (changes.turnFinished) usageFetchedAt = 0;
                broadcast();refreshCatalog(owner,epoch);refreshUsage(owner);
                if (polling.streaming()) { stream = polling; streamOwner = owner; }
            } catch (Exception error) {
                if (stopped) break;
                if(MobileState.pollObsolete(epoch,refreshVersion,requestedSelection,selection,owner==api)){version="";opened="";continue;}
                synchronized (pollLock) {
                    if (polling != null && interruptedPoll == polling && ReconnectPolicy.transportFailed(error)) {
                        // Preserve the stream baseline; an old poll with `after` could wait 20s.
                        syncRecovery.readFailed(epoch, false);
                        if (!readingStream) version = "";
                        verifySelection = true;
                        continue;
                    }
                }
                // A broken read on an established stream has not applied a new version.
                // Try the last merged baseline once; a missing server window yields a full frame.
                long now = SystemClock.elapsedRealtime();
                Diagnostics.recordSyncFailure(error);
                if (readingStream && incremental && syncFailures == 0 && ReconnectPolicy.resumeStream(error, now, resumeAllowedAt)) {
                    syncRecovery.readFailed(epoch, false);
                    resumeAllowedAt = now + 30000;
                    verifySelection = !opened.isEmpty();
                    Diagnostics.recordEvent("sync.stream_resume");
                    continue;
                }
                if ((offered || polling != null && polling.streaming())
                        && (ReconnectPolicy.retryAfterCooldown(error) || error instanceof org.json.JSONException
                            || error instanceof MobileState.SnapshotRequired)) {
                    streamRetryAt = now + 30000;
                    Diagnostics.recordEvent("sync.stream_fallback");
                }
                if (incremental && error instanceof MobileState.SnapshotRequired) {
                    syncRecovery.readFailed(epoch, false);
                    Diagnostics.recordEvent("sync.snapshot_required");
                    version = "";
                    verifySelection = true;
                    continue;
                }
                Diagnostics.recordState("sync", "retrying");
                boolean transportFailed = ReconnectPolicy.linkFailure(error);
                String mode = savedMode();
                if (transportFailed && owner.hasActiveUploads()) {
                    // A failed state poll must not tear down the tunnel carrying an original file.
                    Diagnostics.recordReconnect();
                    syncRecovery.readFailed(epoch, false);
                    setConnecting("原图传输中，正在重试同步…");
                    version = "";
                    opened = "";
                    waitForRetry(epoch, ReconnectPolicy.lanDelay(1), wakeGeneration, true);
                    continue;
                }
                boolean retry = ReconnectPolicy.retryAfterCooldown(error) || error instanceof org.json.JSONException;
                boolean busy = error instanceof RemoteApi.ApiException && ((RemoteApi.ApiException) error).status == 429;
                long delay;
                synchronized (syncRecovery) {
                    if (stopped || owner != api || epoch != refreshVersion) continue;
                    delay = ReconnectPolicy.syncDelay(++syncFailures, foreground, busy);
                    syncRecovery.readFailed(epoch, transportFailed && networkAtStart == networkChangedAt);
                    syncRecovery.failed(retry, busy, now, delay);
                }
                if (retry) Diagnostics.recordReconnect();
                else cancelReads();
                if (ReconnectPolicy.confirmSilently(error, syncFailures, latest != null && latest.optBoolean("online"))) {
                    // A fresh authenticated snapshot confirms both connectivity and the selected chat.
                    version = "";
                    verifySelection = !opened.isEmpty();
                    Diagnostics.recordEvent("sync.confirm");
                    waitForRetry(epoch, delay, wake, true);
                    continue;
                }
                if (transportFailed && "lan".equals(mode) && tryRememberedAddress(owner, epoch, networkAtStart)) {
                    version="";opened="";continue;
                }
                if(MobileState.pollObsolete(epoch,refreshVersion,requestedSelection,selection,owner==api)||stopped)continue;
                try { synchronized(stateLock){latest=MobileState.offline(latest);}syncWait.reset();notifications.disconnected(); } catch (Exception ignored) {}
                connectionAnnounced = false;
                String failure = ConnectionFailure.describe(error);
                NatPierceVpnService.syncState(owner.address, false, failure);
                // The first eligible probe can fall after the fast retries, e.g. after an upload or app switch.
                if (!defaultNetworkLost && ReconnectPolicy.shouldCheckTunnel(syncFailures, mode, error) && canRebuild(owner,epoch,mode)) {
                    boolean lost = ReconnectPolicy.confirmedRouteLoss(() -> owner.readChannel().probe("/v1/info", 2000),
                        () -> !stopped && owner == api && epoch == refreshVersion && wake == wakeGeneration
                            && !defaultNetworkLost && networkAtStart == networkChangedAt && !owner.hasActiveUploads());
                    if (lost && releaseTunnel(owner,epoch,mode)) {
                        syncRecovery.readFailed(epoch, false);
                        syncFailures = 0;
                        version = ""; opened = "";
                        continue;
                    }
                    Diagnostics.recordEvent("sync.tunnel_kept");
                }
                if (!retry || syncFailures > ReconnectPolicy.LIMIT) {
                    Diagnostics.recordState("sync", "failed");
                    phase = ConnectionPhase.ERROR;
                    message = failure;
                    if (retry) message += " · " + delay / 1000 + " 秒后自动重试";
                    broadcast();
                    if (retry) {
                        waitForRetry(epoch, delay, wake, true);
                        if (!stopped && epoch == refreshVersion && owner == api) setConnecting("正在重新连接电脑…");
                    }
                    version = ""; opened = "";
                    continue;
                }
                setConnecting("正在重新连接电脑… " + syncFailures + "/" + ReconnectPolicy.LIMIT);
                if (transportFailed) {
                    try {
                        RemoteApi fresh = new RemoteApi(owner.address,owner.fingerprint,owner.token);
                        synchronized (stateLock) {
                            if (stopped || owner != api || epoch != refreshVersion) continue;
                            replaceRoute(fresh);
                            catalogSynced = false;
                            catalogFetchedAt = 0;
                            usageFetchedAt = 0;
                        }
                        cancelReads();
                    } catch (Exception invalid) { message = ConnectionFailure.describe(invalid); }
                }
                waitForRetry(epoch, delay, wake, true);
                version = ""; opened = "";
            } finally {
                synchronized (pollLock) {
                    if (pollApi == polling) pollApi = null;
                    if (interruptedPoll == polling) {
                        // A last frame can win the race with the asynchronous socket close.
                        if (stream == polling) stream = null;
                        interruptedPoll = null;
                    }
                }
                if (polling != null && polling != stream) polling.retireReadChannel();
            }
        }
        if (stream != null) stream.retireReadChannel();
    }
    private void refreshUsage(RemoteApi owner) {
        String target = selection == null ? "" : selection;
        long epoch = refreshVersion;
        JSONObject cached = usage;
        boolean sameChat = cached == null || target.equals(cached.optString("threadId"));
        if (stopped || syncRecovery.blocked() || syncRecovery.remaining(SystemClock.elapsedRealtime()) > 0
            || owner != api || (sameChat && System.currentTimeMillis() - usageFetchedAt < 15000)
            || !usageLoading.compareAndSet(false, true)) return;
        usageWorker.execute(() -> {
            RemoteApi channel = owner.readChannel();
            usageApi = channel;
            try {
                String path = target.isEmpty() ? "/v1/usage" : "/v1/usage?threadId=" + java.net.URLEncoder.encode(target, "UTF-8");
                JSONObject value = channel.call("GET", path, null, null);
                if (!stopped && !MobileState.pollObsolete(epoch, refreshVersion, target, selection, owner == api)) {
                    usage = value.put("threadId", target).put("computer", owner.fingerprint);
                    sendBroadcast(new Intent(USAGE_UPDATE).setPackage(getPackageName()));
                }
            } catch (Exception ignored) {
                if (!stopped && sameChat && cached != null && !MobileState.pollObsolete(epoch, refreshVersion, target, selection, owner == api)) {
                    try { usage = MobileState.copyFields(cached).put("stale", true); } catch (Exception unused) {}
                    sendBroadcast(new Intent(USAGE_UPDATE).setPackage(getPackageName()));
                }
            } finally {
                channel.cancel();
                usageApi = null;
                boolean obsolete = MobileState.pollObsolete(epoch, refreshVersion, target, selection, owner == api);
                usageFetchedAt = obsolete ? 0 : System.currentTimeMillis();
                usageLoading.set(false);
                if (obsolete && !stopped && api != null && latest != null && latest.optBoolean("online")) refreshUsage(api);
            }
        });
    }
    private void replaceRoute(RemoteApi next) {
        replaceRoute(next,false);
    }
    private void replaceRoute(RemoteApi next, boolean renewedTunnel) {
        RemoteApi previous = api;
        if (!previous.address.equals(next.address)) Diagnostics.resetConnectionQuality();
        api = next;
        if (liveSync != null && (renewedTunnel||!previous.address.equals(next.address))) liveSync.routeChanged();
    }

    @Override public void onDestroy() {
        stopped = true;
        Diagnostics.recordState("sync", "offline");
        if (active == this) active = null;
        if (api != null) api.uploadNetworkReady();
        if (liveSync != null) liveSync.close();
        networkHandler.removeCallbacks(networkChanged);
        try{if(networkCallback!=null)getSystemService(android.net.ConnectivityManager.class).unregisterNetworkCallback(networkCallback);}catch(Exception ignored){}
        cancelReads(); if (api != null) api.cancel(); if (notifications != null) notifications.disconnected();
        archiveWorker.shutdownNow();
        archives.clear();
        try { if (latest != null) latest = MobileState.offline(latest); if (cache != null && latest != null) saveHistory(); } catch (Exception ignored) {}
        usageWorker.shutdownNow();catalogWorker.shutdownNow();worker.shutdownNow();cacheWorker.shutdown(); stopForeground(STOP_FOREGROUND_REMOVE); phase = ConnectionPhase.IDLE; message = "后台同步已停止"; broadcast(); super.onDestroy();
    }
}
