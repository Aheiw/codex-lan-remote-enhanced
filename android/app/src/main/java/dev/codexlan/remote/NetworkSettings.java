package dev.codexlan.remote;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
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
        if (target.isEmpty()) target = previous;
        if (target.isEmpty() && vpn.optBoolean("dhcp")) target = vpn.optString("networkCidr").split("/", 2)[0];
        return target.isEmpty() ? "" : MobileState.connectionAddress(target);
    }
    static boolean canRestore(Context context, String mode) {
        SharedPreferences prefs = preferences(context);
        return mode.equals(prefs.getString("networkMode", "lan")) && !prefs.getBoolean("paused." + mode, false)
            && shouldRestoreVpn(mode, prefs.getString("pausedVpn", ""));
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
    static void pauseVpn(Context context, String mode) {
        preferences(context).edit().putBoolean("paused." + mode, true).apply();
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
    static synchronized void saveVerified(Context context, RemoteApi original, RemoteApi candidate, String mode) throws Exception {
        SecureSession storage = new SecureSession(context);
        JSONObject current = storage.load();
        if (original == null ? current != null : !ConnectionProfile.matches(current, original.address, original.fingerprint, original.token)) {
            throw new Exception("连接已变化，请重新选择电脑");
        }
        if (original == null || !original.fingerprint.equals(candidate.fingerprint)) {
            current = new JSONObject().put("fingerprint", candidate.fingerprint).put("token", candidate.token);
        }
        SharedPreferences prefs = preferences(context);
        storage.save(verifiedProfile(current, prefs.getString("networkMode", "lan"), mode, candidate.address));
        prefs.edit().putString("networkMode", mode).apply();
        resumeVpn(context, mode);
    }
    private static boolean valid(String mode){return "lan".equals(mode)||"natpierce".equals(mode)||"easytier".equals(mode);}
}
