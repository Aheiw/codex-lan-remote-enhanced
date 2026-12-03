package dev.codexlan.remote;

import org.json.JSONObject;

/** Credentials and destination must move together when returning from network settings. */
final class ConnectionProfile {
    static boolean matches(JSONObject saved,String address,String fingerprint,String token){
        return saved!=null&&saved.optString("address").equals(address)
            &&saved.optString("fingerprint").equals(fingerprint)&&saved.optString("token").equals(token);
    }
}
