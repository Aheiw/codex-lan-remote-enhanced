package dev.codexlan.remote;

import org.json.JSONObject;
import java.util.List;

final class NatPierceProfile {
    private static final String[] TARGET_FIELDS = {"target", "targetName", "targetPassword", "shortId", "port"};

    // An online-list number can be assigned to a different computer after a new login.
    // A manually entered code has no independently supplied name and must stay literal.
    static boolean namedShortTarget(JSONObject config) {
        String name = config.optString("targetName");
        return config.optBoolean("shortId") && !name.isEmpty() && !name.equals(config.optString("target"));
    }

    static NatPierceProtocol.Computer listedTarget(JSONObject config, List<NatPierceProtocol.Computer> rows) {
        if (config == null || config.optString("target").isEmpty()) return null;
        boolean byName = namedShortTarget(config);
        NatPierceProtocol.Computer match = null;
        for (NatPierceProtocol.Computer row : rows) {
            if (!byName) {
                if (row.id().equals(config.optString("target"))) return row;
            } else if (row.name().equals(config.optString("targetName"))) {
                if (match != null) return null;
                match = row;
            }
        }
        return match;
    }

    static void resolveShortTarget(JSONObject config, List<NatPierceProtocol.Computer> rows) throws Exception {
        if (!namedShortTarget(config)) return;
        NatPierceProtocol.Computer match = listedTarget(config, rows);
        if (match == null) {
            throw new Exception("无法唯一找到「" + config.optString("targetName") + "」，请检查电脑是否在线或重名，刷新列表后重新选择");
        }
        if (!match.id().equals(config.optString("target")) && !config.optString("targetPassword").isEmpty()) {
            throw new Exception("电脑编号已变化，请重新确认识别码和访问密码");
        }
        config.put("target", match.id()).put("shortId", match.id().length() < 8);
    }

    static JSONObject rememberTarget(JSONObject config, String fingerprint) throws Exception {
        JSONObject verified = new JSONObject().put("fingerprint", fingerprint);
        for (String key : TARGET_FIELDS) verified.put(key, config.opt(key));
        return config.put("verifiedTarget", verified);
    }
    static JSONObject restoreTarget(JSONObject config, JSONObject connection) throws Exception {
        if (config == null || connection == null) throw new Exception("请先连接电脑");
        JSONObject verified = config.optJSONObject("verifiedTarget");
        if (verified == null) return config;
        if (!connection.getString("fingerprint").equals(verified.optString("fingerprint"))) {
            throw new Exception("已切换电脑，请重新选择皎月连目标");
        }
        JSONObject restored = new JSONObject(config.toString());
        for (String key : TARGET_FIELDS) restored.put(key, verified.opt(key));
        return restored;
    }
    static JSONObject credentials(JSONObject saved,String username,String password)throws Exception{
        String user=username==null?"":username.trim();
        if(user.isEmpty()||password==null||password.isEmpty())throw new Exception("请输入皎月连账号和密码");
        // PCIDs and selected-computer access passwords belong to exactly one account.
        JSONObject next=saved!=null&&user.equals(saved.optString("username"))?new JSONObject(saved.toString()):new JSONObject();
        return next.put("username",user).put("password",password);
    }
    static boolean unchanged(JSONObject before,JSONObject current){
        if(before==null||current==null)return before==current;
        for(String key:new String[]{"fingerprint","token","address"})
            if(!before.optString(key).equals(current.optString(key)))return false;
        return true;
    }
}
