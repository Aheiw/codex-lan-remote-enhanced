package dev.codexlan.remote;

import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.IBinder;
import android.os.Build;
import org.json.JSONObject;
import org.json.JSONArray;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Owns background sync; the Activity renders this snapshot or the encrypted cache. */
public final class SessionService extends Service {
    enum ConnectionPhase { IDLE, CONNECTING, CONNECTED, ERROR }
    static final String UPDATE = "dev.codexlan.remote.STATE_CHANGED";
    static final String USAGE_UPDATE = "dev.codexlan.remote.USAGE_CHANGED";
    static final String ACTION_REFRESH_CATALOG = "refresh-catalog";
    static final String ACTION_THREAD_REMOVED = "thread-removed";
    static final String ACTION_THREAD_RENAMED = "thread-renamed";
    static final String ACTION_THREAD_CREATED = "thread-created";
    static volatile JSONObject usage;
    static volatile String usageComputer="";
    private final ExecutorService usageWorker=Executors.newSingleThreadExecutor();
    private final java.util.concurrent.atomic.AtomicBoolean usageLoading=new java.util.concurrent.atomic.AtomicBoolean();
    private volatile long usageFetchedAt;
    private volatile RemoteApi usageApi;
    static volatile JSONObject latest;
    static volatile ConnectionPhase phase = ConnectionPhase.IDLE;
    static volatile String message = "尚未连接";
    private volatile boolean stopped, started;
    private volatile String selection = "";
    private volatile String recoveredSelectionFrom = "";
    private volatile long refreshVersion;
    private volatile RemoteApi api;
    private HistoryCache cache;
    private final ExecutorService cacheWorker=Executors.newSingleThreadExecutor();
    private final java.util.concurrent.atomic.AtomicBoolean cacheWriting=new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicReference<String> pendingCache=new java.util.concurrent.atomic.AtomicReference<>();
    static volatile String cacheFailure="";
    private void syncConnectedMessage() {
        if (phase != ConnectionPhase.CONNECTED) return;
        message = cacheFailure.isEmpty() ? "已连接" : "已连接，但本地历史保存失败（" + cacheFailure + "）";
    }
    private void saveHistory(){
        JSONObject current;
        synchronized(stateLock){current=latest;}
        if(current==null)return;
        try{String snapshot=current.toString();if(snapshot==null)throw new Exception("历史快照正在变化");pendingCache.set(snapshot);}
        catch(Exception error){cacheFailure=error.getClass().getSimpleName();return;}
        flushHistory();
    }
    private void flushHistory(){
        if(cacheWorker.isShutdown()||!cacheWriting.compareAndSet(false,true))return;
        cacheWorker.execute(()->{try{String snapshot;while((snapshot=pendingCache.getAndSet(null))!=null){try{cache.save(snapshot);cacheFailure="";syncConnectedMessage();}catch(Exception error){cacheFailure=error.getClass().getSimpleName();syncConnectedMessage();}if(!stopped)broadcast();}}
            finally{cacheWriting.set(false);if(pendingCache.get()!=null&&!cacheWorker.isShutdown())flushHistory();}});
    }
    private final ExecutorService catalogWorker=Executors.newSingleThreadExecutor();
    private final java.util.concurrent.atomic.AtomicBoolean catalogLoading=new java.util.concurrent.atomic.AtomicBoolean();
    private volatile JSONArray catalogRows=new JSONArray();
    private volatile boolean catalogSynced;
    private volatile long catalogFetchedAt;
    private volatile RemoteApi catalogApi;
    private volatile long lastFailover;
    private volatile long foregroundSyncedEpoch=-1;private volatile String foregroundSyncedSelection="";
    private final Object stateLock=new Object();
    private ChatNotifications notifications;
    private boolean connectionAnnounced;
    private final ExecutorService worker = Executors.newFixedThreadPool(2);
    private final android.os.Handler networkHandler=new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable networkChanged=()->{if(started&&!stopped){refreshVersion++;cancelPoll();}};
    private android.net.ConnectivityManager.NetworkCallback networkCallback;
    @Override public void onCreate(){
        super.onCreate();
        try{
            networkCallback=new android.net.ConnectivityManager.NetworkCallback(){
                private void wake(){networkHandler.removeCallbacks(networkChanged);networkHandler.postDelayed(networkChanged,350);}
                @Override public void onAvailable(android.net.Network network){wake();}
                @Override public void onLost(android.net.Network network){wake();}
                @Override public void onLinkPropertiesChanged(android.net.Network network,android.net.LinkProperties properties){wake();}
            };
            getSystemService(android.net.ConnectivityManager.class).registerDefaultNetworkCallback(networkCallback);
        }catch(Exception unavailable){networkCallback=null;}
    }
    @Override public IBinder onBind(Intent intent) { return null; }
    @Override public int onStartCommand(Intent intent, int flags, int id) {
        if (intent == null || "stop".equals(intent.getAction())) { stopSelf(); return START_NOT_STICKY; }
        try {
            long beforeRefresh=refreshVersion;
            if(started) {
                JSONObject saved=new SecureSession(this).load();
                if(saved==null || !api.fingerprint.equals(saved.optString("fingerprint")))throw new Exception("切换地址需要相同电脑身份");
                if(!ConnectionProfile.matches(saved,api.address,api.fingerprint,api.token)){
                    RemoteApi replacement=new RemoteApi(saved.getString("address"),saved.getString("fingerprint"),saved.getString("token"));
                    api=replacement;refreshVersion++;phase=ConnectionPhase.CONNECTING;message="正在同步电脑会话…";
                }
                if("switch-address".equals(intent.getAction())&&"lan".equals(intent.getStringExtra("networkMode"))){EasyTierVpnService.disconnect(this);NatPierceVpnService.disconnect(this);}
            }
            if (!started) {
                JSONObject connection = new SecureSession(this).load(); if (connection == null) { stopSelf(); return START_NOT_STICKY; }
                api = new RemoteApi(connection.getString("address"), connection.getString("fingerprint"), connection.getString("token"));
                if(!api.fingerprint.equals(usageComputer)){usage=null;usageComputer=api.fingerprint;}
                cache = new HistoryCache(this, api.fingerprint);
                try { latest = MobileState.offline(cache.load()); } catch (Exception damaged) { latest = new JSONObject(); }
                latest.put("computer", api.fingerprint); selection = latest.optString("selectedThreadId");
                notifications = new ChatNotifications(this, api.fingerprint);
                if (Build.VERSION.SDK_INT >= 34) startForeground(8, notifications.background(), ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING);
                else startForeground(8, notifications.background());
                started = true;
                if (latest.optJSONArray("threads") != null) broadcast();
                worker.execute(this::poll);
            }
            if (intent.hasExtra("threadId") && !intent.getStringExtra("threadId").equals(selection)) {
                selection = intent.getStringExtra("threadId");recoveredSelectionFrom=""; refreshVersion++;
                synchronized(stateLock){if(latest!=null)latest.put("selectedThreadId",selection);}
            }
            if (ACTION_THREAD_REMOVED.equals(intent.getAction())) {
                String removedId = intent.getStringExtra("removedThreadId");
                synchronized (stateLock) {
                    if (latest != null) {
                        latest = MobileState.removeThread(latest, removedId);
                        JSONArray updatedCatalog = latest.optJSONArray("catalog");
                        if (updatedCatalog != null) catalogRows = updatedCatalog;
                        if (removedId != null && removedId.equals(selection)) {
                            selection = latest.optString("selectedThreadId");
                            recoveredSelectionFrom = "";
                            refreshVersion++;
                        }
                    }
                }
                catalogFetchedAt = 0;
                saveHistory();
                broadcast();
                if (api != null && !stopped) refreshCatalog(api, refreshVersion);
            } else if (ACTION_THREAD_RENAMED.equals(intent.getAction())) {
                String renamedId = intent.getStringExtra("renamedThreadId");
                String nextName = intent.getStringExtra("name");
                synchronized (stateLock) {
                    if (latest != null) {
                        latest = MobileState.renameThread(latest, renamedId, nextName);
                        JSONArray updatedCatalog = latest.optJSONArray("catalog");
                        if (updatedCatalog != null) catalogRows = updatedCatalog;
                    }
                }
                catalogFetchedAt = 0;
                saveHistory();
                broadcast();
                if (api != null && !stopped) refreshCatalog(api, refreshVersion);
            } else if (ACTION_THREAD_CREATED.equals(intent.getAction())) {
                String createdId = intent.getStringExtra("createdThreadId");
                String createdName = intent.getStringExtra("name");
                String baseId = intent.getStringExtra("baseThreadId");
                synchronized (stateLock) {
                    if (latest != null && createdId != null && !createdId.isEmpty()) {
                        latest = MobileState.addCreatedThread(latest, createdId, createdName, baseId);
                        JSONArray updatedCatalog = latest.optJSONArray("catalog");
                        if (updatedCatalog != null) catalogRows = updatedCatalog;
                        selection = createdId;
                        recoveredSelectionFrom = "";
                        refreshVersion++;
                    }
                }
                saveHistory();
                broadcast();
            } else if (ACTION_THREAD_CREATED.equals(intent.getAction())) {
                String createdId = intent.getStringExtra("createdThreadId");
                String createdName = intent.getStringExtra("name");
                String baseId = intent.getStringExtra("baseThreadId");
                synchronized (stateLock) {
                    if (latest != null && createdId != null && !createdId.isEmpty()) {
                        latest = MobileState.addCreatedThread(latest, createdId, createdName, baseId);
                        JSONArray updatedCatalog = latest.optJSONArray("catalog");
                        if (updatedCatalog != null) catalogRows = updatedCatalog;
                        selection = createdId;
                        recoveredSelectionFrom = "";
                        refreshVersion++;
                    }
                }
                saveHistory();
                broadcast();
            } else if (ACTION_REFRESH_CATALOG.equals(intent.getAction())) {
                catalogFetchedAt = 0;
                if (api != null && !stopped) refreshCatalog(api, refreshVersion);
            } else if ("refresh-usage".equals(intent.getAction())) {
                usageFetchedAt = 0;
                if (api != null && !stopped) refreshUsage(api);
            }
            if ("refresh".equals(intent.getAction())) { refreshVersion++; catalogFetchedAt = 0; }
            // A refresh wakes only the read poll, never an approval submission.
            if (beforeRefresh!=refreshVersion) cancelPoll();
            if ("approval".equals(intent.getAction())) {
                String payload = intent.getStringExtra("command");
                worker.execute(() -> {
                    try {
                        JSONObject command = new JSONObject(payload);
                        String key = UUID.nameUUIDFromBytes((api.fingerprint + payload).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
                        api.call("POST", "/v1/command", command, key); message = "审批已提交，等待电脑状态确认";
                    } catch (Exception error) { message = "审批未确认，请打开聊天查看：" + error.getMessage(); }
                    broadcast();
                });
            }
        } catch (Exception error) { phase = ConnectionPhase.ERROR; message = "后台同步启动失败："+ConnectionFailure.describe(error);broadcast();stopSelf(); }
        return START_NOT_STICKY;
    }
    private void broadcast() { sendBroadcast(new Intent(UPDATE).setPackage(getPackageName())); }
    private final Object pollLock = new Object();
    private RemoteApi pollApi;
    private RemoteApi rememberedLanApi;
    private void rememberConnectedLan(RemoteApi owner){
        if(rememberedLanApi==owner||!"lan".equals(NetworkSettings.preferences(this).getString("networkMode","lan")))return;
        try{SecureSession storage=new SecureSession(this);JSONObject saved=storage.load();if(saved!=null&&owner.fingerprint.equals(saved.optString("fingerprint"))&&owner.address.equals(saved.optString("address"))){storage.save(ConnectionHistory.remember(saved,owner.address,"lan"));rememberedLanApi=owner;}}catch(Exception ignored){}
    }
    private void cancelPoll(){synchronized(pollLock){if(pollApi!=null)pollApi.cancel();}}
    private boolean selectedSynchronized(){
        if(foregroundSyncedEpoch!=refreshVersion||!foregroundSyncedSelection.equals(selection))return false;
        JSONArray threads=latest==null?null:latest.optJSONArray("threads");if(threads==null||selection==null||selection.isEmpty())return false;
        for(int i=0;i<threads.length();i++){JSONObject row=threads.optJSONObject(i);if(row!=null&&selection.equals(row.optString("id")))return row.optBoolean("historyReady");}return false;
    }
    private boolean tryRememberedAddress(RemoteApi owner){
        if(!"lan".equals(NetworkSettings.preferences(this).getString("networkMode","lan"))||System.currentTimeMillis()-lastFailover<10000)return false;
        lastFailover=System.currentTimeMillis();try{SecureSession session=new SecureSession(this);JSONObject saved=session.load();if(saved==null||!owner.fingerprint.equals(saved.optString("fingerprint")))return false;
            ConnectionHistory.remember(saved,owner.address,"lan");
            for(String address:ConnectionHistory.addresses(saved)){if(address.equals(owner.address)||stopped||owner!=api)continue;RemoteApi candidate=new RemoteApi(address,owner.fingerprint,owner.token);
                try{candidate.call("GET","/v1/threads",null,null,1500,3500);if(stopped||owner!=api)return false;JSONObject current=session.load();if(current==null||!owner.fingerprint.equals(current.optString("fingerprint")))return false;
                    current.put("address",candidate.address);JSONObject profiles=current.optJSONObject("addresses");if(profiles==null)profiles=new JSONObject();profiles.put("lan",candidate.address);current.put("addresses",profiles);session.save(ConnectionHistory.remember(current,candidate.address,"lan"));api=candidate;refreshVersion++;message="已自动切换到历史局域网地址";broadcast();return true;
                }catch(Exception ignored){}finally{candidate.cancel();}
            }
        }catch(Exception ignored){}return false;
    }
    private static final int MAX_PREFETCH_THREADS = 40;
    private void refreshCatalog(RemoteApi owner,long epoch){
        if(stopped||(catalogFetchedAt!=0&&System.currentTimeMillis()-catalogFetchedAt<30000)||!catalogLoading.compareAndSet(false,true))return;
        catalogWorker.execute(()->{RemoteApi channel=owner.readChannel();catalogApi=channel;try{
            JSONObject response=channel.call("GET","/v1/threads",null,null);
            JSONArray rows=response.getJSONArray("threads");
            if(!stopped&&owner==api){
                catalogSynced=true;
                catalogRows=rows;
                java.util.Map<String,JSONObject> cachedById=new java.util.HashMap<>();
                boolean switched=false;
                synchronized(stateLock){
                    latest=MobileState.pruneCatalog(latest,rows);
                    latest.put("canManageThreads",response.optBoolean("canManageThreads",latest.optBoolean("canManageThreads")));
                    if(!selection.isEmpty()&&!MobileState.catalogContains(rows,selection)){
                        recoveredSelectionFrom=selection;selection=latest.optString("selectedThreadId");refreshVersion++;switched=true;
                    }else if((selection==null||selection.isEmpty())&&rows.length()>0){
                        selection=rows.getJSONObject(0).getString("id");latest.put("selectedThreadId",selection);refreshVersion++;switched=true;
                    }
                    JSONArray chats=latest.optJSONArray("threads");
                    if(chats!=null)for(int j=0;j<chats.length();j++){JSONObject item=chats.optJSONObject(j);if(item!=null)cachedById.put(item.optString("id"),item);}
                }
                if(switched)cancelPoll();
                saveHistory();
                broadcast();
                int fetched=0,limit=Math.min(rows.length(),MAX_PREFETCH_THREADS);
                for(int i=0;i<limit&&!stopped&&owner==api&&epoch==refreshVersion&&selectedSynchronized();i++){
                    JSONObject row=rows.getJSONObject(i);String id=row.getString("id");JSONObject cached=cachedById.get(id);
                    if(cached!=null&&(id.equals(selection)&&cached.optBoolean("ready")||cached.optBoolean("historyReady")&&cached.optLong("historyUpdatedAt",-1)==row.optLong("updatedAt")))continue;
                    try{
                        JSONObject history=channel.call("GET","/v1/history?threadId="+java.net.URLEncoder.encode(id,"UTF-8"),null,null).getJSONObject("thread");
                        if(stopped||owner!=api||epoch!=refreshVersion)break;
                        synchronized(stateLock){latest=MobileState.mergeHistory(latest,history).put("catalog",rows).put("catalogAuthoritative",true);}
                        fetched++;
                        if(fetched%10==0){saveHistory();broadcast();}
                    }catch(Exception unavailable){if(unavailable.getMessage()!=null&&unavailable.getMessage().contains("不支持"))break;}
                }
                if(fetched>0&&!stopped&&owner==api){saveHistory();broadcast();}
            }
        }catch(Exception ignored){}finally{if(owner==api&&epoch==refreshVersion)catalogFetchedAt=System.currentTimeMillis();channel.cancel();catalogApi=null;catalogLoading.set(false);}});
    }
    private void poll() {
        String version = "", opened = "", savedVersion = ""; long savedAt = 0, refreshed = refreshVersion;
        JSONArray cachedCatalog=latest.optJSONArray("catalog");if(cachedCatalog!=null)catalogRows=cachedCatalog;
        while (!stopped) {
            long epoch=refreshVersion;String requestedSelection=selection;RemoteApi owner=api;
            RemoteApi polling=null;
            try {
                polling=owner.readChannel();
                synchronized(pollLock){pollApi=polling;}
                String desired = selection == null ? "" : selection;
                if (refreshed != refreshVersion) { refreshed = refreshVersion; version = ""; opened = ""; catalogFetchedAt = 0; }
                if (!desired.isEmpty() && !desired.equals(opened)) {
                    try{polling.call("POST", "/v1/select", new JSONObject().put("threadId", desired), null);opened=desired;}
                    catch(RemoteApi.ApiException error){
                        if(error.status!=404&&error.status!=403)throw error;
                        JSONArray available=polling.call("GET","/v1/threads",null,null).getJSONArray("threads");
                        if(MobileState.pollObsolete(epoch,refreshVersion,requestedSelection,selection,owner==api))continue;
                        // Older plugins may report a deleted/out-of-scope saved chat as 403.
                        // Only recover when the server's authorized catalog no longer contains it.
                        if(MobileState.catalogContains(available,desired))throw error;
                        String replacement=MobileState.replacementSelection(available,desired);catalogSynced=true;catalogRows=available;recoveredSelectionFrom=desired;selection=replacement;
                        refreshVersion++;synchronized(stateLock){latest=MobileState.pruneCatalog(latest,available).put("selectedThreadId",replacement).put("recoveredSelectionFrom",desired).put("online",true);}saveHistory();broadcast();version="";opened="";continue;
                    }
                    version = "";
                }
                if(MobileState.pollObsolete(epoch,refreshVersion,requestedSelection,selection,owner==api))continue;
                JSONObject incoming = polling.call("GET", "/v1/state?delta=1" + (version.isEmpty() ? "" : "&after=" + version), null, null);
                if(MobileState.pollObsolete(epoch,refreshVersion,requestedSelection,selection,owner==api))continue;
                version = String.valueOf(incoming.getLong("version"));
                JSONObject previous,merged;
                synchronized(stateLock){if(MobileState.pollObsolete(epoch,refreshVersion,requestedSelection,selection,owner==api))continue;previous=latest;merged=MobileState.merge(previous,incoming);
                    if(catalogSynced)merged=MobileState.pruneCatalog(merged,catalogRows);
                    else merged.put("catalog",catalogRows);
                    if((selection==null||selection.isEmpty())&&recoveredSelectionFrom.isEmpty()){JSONArray threads=merged.optJSONArray("threads");if(threads!=null&&threads.length()>0)selection=threads.getJSONObject(0).getString("id");}
                    if(previous!=null&&previous.has("canManageThreads"))merged.put("canManageThreads",previous.optBoolean("canManageThreads"));
                    merged.put("selectedThreadId",selection).put("recoveredSelectionFrom",recoveredSelectionFrom).put("online",true).put("computer",api.fingerprint);latest=merged;}
                JSONArray arrived=incoming.optJSONArray("threads");if(arrived!=null)for(int i=0;i<arrived.length();i++){JSONObject row=arrived.getJSONObject(i);if(selection.equals(row.optString("id"))&&row.optBoolean("historyReady")){if(foregroundSyncedEpoch!=epoch||!selection.equals(foregroundSyncedSelection))catalogFetchedAt=0;foregroundSyncedEpoch=epoch;foregroundSyncedSelection=selection;break;}}
                notifications.update(previous, merged); phase = ConnectionPhase.CONNECTED; syncConnectedMessage(); rememberConnectedLan(owner);
                NatPierceVpnService.syncState(owner.address,true,"");
                if (MobileState.alerts(previous, merged).length() > 0 || (!version.equals(savedVersion) && System.currentTimeMillis() - savedAt > 2000)) {
                    saveHistory(); savedAt = System.currentTimeMillis(); savedVersion = version;
                }
                // One brief success notice per sync session; polling/reconnection never reposts it.
                if (!connectionAnnounced) { connectionAnnounced = true; notifications.connected(); }
                if (turnFinished(previous, merged)) usageFetchedAt = 0;
                broadcast();refreshCatalog(owner,epoch);refreshUsage(owner);
            } catch (Exception error) {
                if (stopped) break;
                if(MobileState.pollObsolete(epoch,refreshVersion,requestedSelection,selection,owner==api)){version="";opened="";continue;}
                if(tryRememberedAddress(owner)){version="";opened="";continue;}
                try { synchronized(stateLock){latest=MobileState.offline(latest);}notifications.disconnected(); } catch (Exception ignored) {}
                phase = ConnectionPhase.ERROR; message = ConnectionFailure.describe(error);NatPierceVpnService.syncState(owner.address,false,message); broadcast();
                try { Thread.sleep(2000); } catch (InterruptedException ignored) { break; }
                version = ""; opened = "";
            } finally { synchronized(pollLock){if(pollApi==polling)pollApi=null;}if(polling!=null)polling.cancel(); }
        }
    }
    private static boolean turnFinished(JSONObject previous,JSONObject merged){
        if(previous==null||merged==null)return false;
        JSONArray prevThreads=previous.optJSONArray("threads"),nextThreads=merged.optJSONArray("threads");
        if(prevThreads==null||nextThreads==null)return false;
        for(int i=0;i<prevThreads.length();i++){
            JSONObject prev=prevThreads.optJSONObject(i);if(prev==null)continue;
            String prevActive=MobileState.activeTurnId(prev);
            if(prevActive.isEmpty())continue;
            String id=prev.optString("id");
            for(int j=0;j<nextThreads.length();j++){
                JSONObject next=nextThreads.optJSONObject(j);
                if(next!=null&&id.equals(next.optString("id"))&&!prevActive.equals(MobileState.activeTurnId(next)))return true;
            }
        }
        return false;
    }
    private void refreshUsage(RemoteApi owner){
        if(stopped||System.currentTimeMillis()-usageFetchedAt<15000||!usageLoading.compareAndSet(false,true))return;
        usageWorker.execute(()->{RemoteApi channel=owner.readChannel();usageApi=channel;try{
            JSONObject value=channel.call("GET","/v1/usage",null,null);
            if(!stopped&&owner==api){usage=value;usageComputer=owner.fingerprint;sendBroadcast(new Intent(USAGE_UPDATE).setPackage(getPackageName()));}
        }catch(Exception ignored){if(!stopped&&owner==api){if(usage!=null)try{usage=MobileState.copyFields(usage).put("stale",true);}catch(Exception unused){}sendBroadcast(new Intent(USAGE_UPDATE).setPackage(getPackageName()));} }
        finally{if(owner==api)usageFetchedAt=System.currentTimeMillis();channel.cancel();usageApi=null;usageLoading.set(false);}});
    }
    @Override public void onDestroy() {
        networkHandler.removeCallbacks(networkChanged);
        try{if(networkCallback!=null)getSystemService(android.net.ConnectivityManager.class).unregisterNetworkCallback(networkCallback);}catch(Exception ignored){}
        stopped = true;cancelPoll(); if (api != null) api.cancel(); if (notifications != null) notifications.disconnected();
        try { if (latest != null) latest = MobileState.offline(latest); if (cache != null && latest != null) saveHistory(); } catch (Exception ignored) {}
        if(usageApi!=null)usageApi.cancel();usageWorker.shutdownNow();if(catalogApi!=null)catalogApi.cancel();catalogWorker.shutdownNow();worker.shutdownNow();cacheWorker.shutdown(); stopForeground(STOP_FOREGROUND_REMOVE); phase = ConnectionPhase.IDLE; message = "后台同步已停止"; broadcast(); super.onDestroy();
    }
}
