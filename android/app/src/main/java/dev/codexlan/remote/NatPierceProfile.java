package dev.codexlan.remote;

import org.json.JSONObject;

final class NatPierceProfile {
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
