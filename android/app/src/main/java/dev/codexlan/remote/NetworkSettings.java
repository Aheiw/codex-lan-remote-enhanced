package dev.codexlan.remote;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONObject;

/** One network preference store shared by the Activity and background services. */
final class NetworkSettings {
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
        JSONObject addresses=connection==null?null:connection.optJSONObject("addresses");
        if(addresses!=null&&valid(background)&&!connection.optString("address").isEmpty()
            &&connection.optString("address").equals(addresses.optString(background)))return background;
        return valid(ui)?ui:"lan";
    }
    private static boolean valid(String mode){return "lan".equals(mode)||"natpierce".equals(mode)||"easytier".equals(mode);}
}
