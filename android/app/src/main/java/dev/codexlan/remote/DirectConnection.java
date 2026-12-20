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

    static JSONObject verify(RemoteApi candidate, boolean easyTier) throws Exception {
        JSONObject verified = easyTier ? candidate.probe("/v1/threads", 10000)
            : candidate.call("GET", "/v1/state?delta=1", null, null, 3000, 10000);
        if (!easyTier) verified.getLong("version");
        verified.getJSONArray("threads");
        return verified;
    }

    static void verifyEasyTier(RemoteApi candidate) throws Exception {
        candidate.probe("/v1/info", 3500);
        verify(candidate, true);
    }
}
