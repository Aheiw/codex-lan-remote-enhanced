package dev.codexlan.remote;

import java.util.List;
import org.json.JSONObject;

final class DirectConnection {
    static List<String> lanTargets(JSONObject session, JSONObject hints) throws Exception {
        JSONObject candidates = new JSONObject().put("lanHistory", session.optJSONArray("lanHistory"))
            .put("addresses", session.optJSONObject("addresses"));
        if (hints != null) ConnectionHistory.remember(candidates, hints.optString("lan"), "lan");
        if ("lan".equals(session.optString("lastMode"))) {
            ConnectionHistory.remember(candidates, session.optString("address"), "lan");
        }
        return ConnectionHistory.addresses(candidates);
    }

    static JSONObject verifyLan(RemoteApi candidate) throws Exception {
        JSONObject verified = candidate.call("GET", "/v1/state?delta=1", null, null, 3000, 10000);
        verified.getLong("version");
        verified.getJSONArray("threads");
        return verified;
    }

    interface Probe {
        JSONObject get(String path, int timeoutMs) throws Exception;
    }

    static void verifyEasyTier(RemoteApi candidate) throws Exception {
        verifySession(candidate::probe);
    }

    static JSONObject verifySession(Probe probe) throws Exception {
        try {
            JSONObject result = probe.get("/v1/session", 4500);
            if (!result.getBoolean("authenticated")) {
                throw new RemoteApi.ApiException(401, "电脑未确认授权");
            }
            return result;
        } catch (RemoteApi.ApiException error) {
            // Plugins before render.60 only support DELETE on /v1/session.
            if (error.status != 404) throw error;
            JSONObject result = probe.get("/v1/threads", 15000);
            result.getJSONArray("threads");
            return result;
        }
    }
}
