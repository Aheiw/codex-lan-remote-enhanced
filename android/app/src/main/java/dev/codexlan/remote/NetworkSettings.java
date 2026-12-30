package dev.codexlan.remote;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.VpnService;
import org.json.JSONObject;

/** One network preference store shared by the Activity and background services. */
final class NetworkSettings {
    static String connectionLabel(String status, String mode, boolean online, JSONObject path) {
        String name = "easytier".equals(mode) ? "EasyTier" : "natpierce".equals(mode) ? "皎月连" : "局域网";
        String prefix = ("已连接电脑".equals(status) ? "已连接" : status) + " · " + name;
        if (!online) return prefix;
        if ("lan".equals(mode)) return prefix + " · 直连";
        // The desktop reports EasyTier peers even when the phone uses a different transport.
        String route = path != null && mode.equals(path.optString("mode", "easytier")) ? path.optString("route") : "";
        if ("direct".equals(route)) return prefix + " · 直连";
        if ("relay".equals(route)) return prefix + " · 中转";
        if ("mixed".equals(route)) return prefix + " · 多线路";
        return prefix + ("natpierce".equals(mode) ? " · 路径未知" : " · 线路确认中");
    }
    static synchronized SharedPreferences preferences(Context context){
        SharedPreferences unified=context.getSharedPreferences("network-settings",Context.MODE_PRIVATE);
        if(!unified.contains("networkMode")){
            String className=MainActivity.class.getName(),prefix=context.getPackageName()+".";
            String activityName=className.startsWith(prefix)?className.substring(prefix.length()):className;
            String ui=context.getSharedPreferences(activityName,Context.MODE_PRIVATE).getString("networkMode","lan");
            String background=context.getSharedPreferences("MainActivity",Context.MODE_PRIVATE).getString("networkMode","");
            JSONObject connection=null;try{connection=new SecureSession(context).load();}catch(Exception ignored){}
            unified.edit().putString("networkMode",restoredMode(connection,ui,background)).commit();
        }
        return unified;
    }
    static String restoredMode(JSONObject connection,String ui,String background){
        if(connection!=null && valid(connection.optString("lastMode")))return connection.optString("lastMode");
        JSONObject addresses=connection==null?null:connection.optJSONObject("addresses");
        if(addresses!=null&&valid(background)&&!connection.optString("address").isEmpty()
            &&connection.optString("address").equals(addresses.optString(background)))return background;
        if(addresses!=null&&!connection.optString("address").isEmpty()){
            for(String mode:new String[]{ui,"natpierce","lan","easytier"}){
                if(valid(mode)&&connection.optString("address").equals(addresses.optString(mode)))return mode;
            }
        }
        return valid(ui)?ui:"lan";
    }
    static void restoreMode(Context context, JSONObject saved) {
        SharedPreferences prefs = preferences(context);
        String current = prefs.getString("networkMode", "lan");
        String mode = restoredMode(saved, current, "");
        if (!current.equals(mode)) prefs.edit().putString("networkMode", mode).apply();
    }
    static boolean shouldRestoreVpn(String mode, String paused) {
        return ("natpierce".equals(mode) || "easytier".equals(mode)) && !mode.equals(paused);
    }
    static boolean shouldOfferEasyTierReconnect(String mode, boolean canRestore, boolean configured) {
        return "easytier".equals(mode) && !canRestore && configured;
    }
    static String easyTierTarget(JSONObject vpn, String previous) throws Exception {
        String target = vpn.optString("computer").trim();
        if (target.isEmpty() && vpn.optBoolean("dhcp")) {
            String host = vpn.optString("networkCidr").trim().split("/", 2)[0];
            // A saved port belongs to the same computer, never to an old VPN profile.
            if (!host.isEmpty() && (previous.isEmpty() || !host.equals(new java.net.URI(MobileState.connectionAddress(previous)).getHost()))) {
                target = host;
            }
        }
        if (target.isEmpty()) target = previous;
        return target.isEmpty() ? "" : MobileState.connectionAddress(target);
    }
    static boolean canRestore(Context context, String mode) {
        SharedPreferences prefs = preferences(context);
        return mode.equals(prefs.getString("networkMode", "lan")) && !prefs.getBoolean("paused." + mode, false)
            && shouldRestoreVpn(mode, prefs.getString("pausedVpn", ""));
    }
    static boolean smartRouteEnabled(Context context) {
        SharedPreferences prefs = preferences(context);
        return prefs.getBoolean("smartRoute", false) && SmartRoutePolicy.supported(prefs.getString("networkMode", ""));
    }
    static synchronized void setSmartRoute(Context context, boolean enabled) {
        SharedPreferences prefs = preferences(context);
        prefs.edit().putBoolean("smartRoute", enabled && SmartRoutePolicy.supported(prefs.getString("networkMode", ""))).apply();
    }
    static boolean smartRoutePaused(Context context) {
        SharedPreferences prefs = preferences(context);
        return prefs.getBoolean("paused.lan", false) || prefs.getBoolean("paused.easytier", false)
            || SmartRoutePolicy.supported(prefs.getString("pausedVpn", ""));
    }

    // A physical network handle is used only in memory, to invalidate observations across handovers.
    static long smartNetwork(Context context, SmartRoutePolicy.Target target) {
        if (target == SmartRoutePolicy.Target.NONE || EasyTierVpnService.releasing()) return 0;
        try {
            ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
            Network active = manager.getActiveNetwork();
            if (active == null) return 0;
            Network local = null, physical = null;
            boolean sawActive = false, sawVpn = false, otherVpn = false;
            for (Network network : manager.getAllNetworks()) {
                NetworkCapabilities caps = manager.getNetworkCapabilities(network);
                if (caps == null) return 0;
                boolean current = network.equals(active);
                sawActive |= current;
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    // Also check split tunnels that aren't the default. Older Android releases
                    // expose VPN consent, but not the owning UID.
                    otherVpn |= sawVpn || !EasyTierVpnService.isReady() || android.os.Build.VERSION.SDK_INT >= 30
                        && caps.getOwnerUid() != android.os.Process.myUid();
                    sawVpn = true;
                } else if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) {
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                            || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                        if (current || local == null) local = network;
                    }
                    if (current || physical == null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                        physical = network;
                    }
                }
            }
            if (local != null && (target == SmartRoutePolicy.Target.LAN || !active.equals(physical))) physical = local;
            boolean nat = NatPierceVpnService.running || NatPierceVpnService.releasing();
            boolean authorized = sawActive && !nat && !otherVpn && physical != null
                && (target != SmartRoutePolicy.Target.LAN || local != null) && VpnService.prepare(context) == null;
            if (!SmartRoutePolicy.networkAllowed(target, sawActive && physical != null, local != null, nat, otherVpn, authorized)) return 0;
            return physical.getNetworkHandle();
        } catch (RuntimeException unavailable) { return 0; }
    }
    static boolean availableForVpn(Context context, boolean visible, boolean syncDemand) {
        try {
            ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
            NetworkCapabilities network = manager.getNetworkCapabilities(manager.getActiveNetwork());
            if (!ReconnectPolicy.mayRestore(visible, syncDemand, network != null,
                    network != null && network.hasTransport(NetworkCapabilities.TRANSPORT_VPN))) return false;
            // A split tunnel can be active while Wi-Fi is still the default network.
            for (android.net.Network candidate : manager.getAllNetworks()) {
                NetworkCapabilities caps = manager.getNetworkCapabilities(candidate);
                if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return false;
            }
            return true;
        } catch (RuntimeException unavailable) { return false; }
    }
    static synchronized void pauseVpn(Context context, String mode) {
        SharedPreferences.Editor editor = preferences(context).edit().putBoolean("paused." + mode, true);
        if (SmartRoutePolicy.supported(mode)) editor.putBoolean("smartRoute", false);
        editor.apply();
    }
    static void resumeVpn(Context context, String mode) {
        SharedPreferences prefs = preferences(context);
        SharedPreferences.Editor editor = prefs.edit().remove("paused." + mode);
        if (mode.equals(prefs.getString("pausedVpn", ""))) editor.remove("pausedVpn");
        editor.apply();
    }
    static JSONObject verifiedProfile(JSONObject saved, String previous, String mode, String address) throws Exception {
        JSONObject profiles = saved.optJSONObject("addresses");
        if (profiles == null) profiles = new JSONObject();
        if (valid(previous) && !saved.optString("address").isEmpty()) profiles.put(previous, saved.getString("address"));
        profiles.put(mode, address);
        saved.put("address", address).put("addresses", profiles).put("lastMode", mode);
        return ConnectionHistory.remember(saved, address, mode);
    }
    static void saveVerified(Context context, RemoteApi original, RemoteApi candidate, String mode) throws Exception {
        saveVerified(context, original, candidate, mode, false);
    }
    static void saveSmartRoute(Context context, RemoteApi original, RemoteApi candidate, String mode) throws Exception {
        if (original == null || original.hasActiveUploads() || candidate.hasActiveUploads()) throw new Exception("智能线路已取消");
        saveVerified(context, original, candidate, mode, true);
    }
    private static synchronized void saveVerified(Context context, RemoteApi original, RemoteApi candidate, String mode, boolean smart) throws Exception {
        SecureSession storage = new SecureSession(context);
        JSONObject current = storage.load();
        if (original == null ? current != null : !ConnectionProfile.matches(current, original.address, original.fingerprint, original.token)) {
            throw new Exception("连接已变化，请重新选择电脑");
        }
        SharedPreferences prefs = preferences(context);
        String previous = prefs.getString("networkMode", "lan");
        if (smart && (!smartRouteEnabled(context) || smartRoutePaused(context)
                || original == null || original.token == null || original.token.isEmpty()
                || !original.fingerprint.equals(candidate.fingerprint) || !original.token.equals(candidate.token)
                || !SmartRoutePolicy.canSwitch(previous, current.optString("lastMode", previous), mode) || PairingCoordinator.busy()
                || NatPierceVpnService.running || NatPierceVpnService.releasing())) {
            throw new Exception("智能线路已取消");
        }
        if (original == null || !original.fingerprint.equals(candidate.fingerprint)) {
            current = new JSONObject().put("fingerprint", candidate.fingerprint).put("token", candidate.token);
        }
        storage.save(verifiedProfile(current, previous, mode, candidate.address));
        prefs.edit().putString("networkMode", mode).apply();
        if (!smart) resumeVpn(context, mode);
    }
    private static boolean valid(String mode){return "lan".equals(mode)||"natpierce".equals(mode)||"easytier".equals(mode);}
}
