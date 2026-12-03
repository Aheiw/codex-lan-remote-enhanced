package dev.codexlan.remote;

import android.content.Context;
import android.content.Intent;
import org.json.JSONObject;
import java.util.function.BooleanSupplier;

/** Connects to the selected tunnel peer, preserving the existing computer certificate. */
final class NatPierceConnection {
    static void connect(Context context,String server,int port,BooleanSupplier active)throws Exception{
        if(!LanDiscovery.privateIp(server))throw new Exception("电脑未返回局域网虚拟地址，请检查皎月连组网模式");
        String address=MobileState.connectionAddress(server+":"+port);
        SecureSession storage=new SecureSession(context);JSONObject before=storage.load();
        if(PairingCoordinator.busy())throw new Exception("请先完成或取消当前扫码配对，再连接皎月连");
        RemoteApi candidate=null;
        // Wait only for this chosen peer; VPN broadcast discovery is neither needed nor reliable.
        long deadline=android.os.SystemClock.elapsedRealtime()+30000;
        while(active.getAsBoolean()){
            try{
                candidate=before==null?LanDiscovery.candidate(address):new RemoteApi(address,before.getString("fingerprint"),before.getString("token"));
                JSONObject response=candidate.call("GET",before==null?"/v1/info":"/v1/state?delta=1",null,null,4000,12000);
                if(before!=null){response.getLong("version");response.getJSONArray("threads");}break;
            }catch(Exception unavailable){
                if(candidate!=null)candidate.cancel();candidate=null;
                if(unavailable instanceof RemoteApi.ApiException||unavailable instanceof javax.net.ssl.SSLException
                    ||android.os.SystemClock.elapsedRealtime()>=deadline)throw new Exception(ConnectionFailure.describe(unavailable));
                Thread.sleep(400);
            }
        }
        if(!active.getAsBoolean()||candidate==null)return;
        try{
            if(before==null){
                JSONObject info=candidate.call("GET","/v1/info",null,null,2500,3000);
                if(!info.optBoolean("lanNoPair"))throw new Exception("皎月连已接通。请在电脑插件开启“组网免扫码连接”，或返回连接引导扫码配对。");
                if(!active.getAsBoolean())return;
                // Never automatically retry this credential-creating request.
                candidate.token=candidate.call("POST","/v1/lan-connect",new JSONObject().put("name",android.os.Build.MODEL),null,3000,8000).getString("token");
                JSONObject initial=candidate.call("GET","/v1/state?delta=1",null,null,4000,12000);
                initial.getLong("version");initial.getJSONArray("threads");
            }
            if(!active.getAsBoolean())return;
            JSONObject current=storage.load();
            if(!NatPierceProfile.unchanged(before,current))
                throw new Exception("电脑连接已在其他页面修改，请重新点击连接");
            if(current==null)current=new JSONObject().put("fingerprint",candidate.fingerprint).put("token",candidate.token);
            JSONObject addresses=current.optJSONObject("addresses");if(addresses==null)addresses=new JSONObject();
            String previous=NetworkSettings.preferences(context).getString("networkMode","lan");
            if(before!=null)addresses.put(previous,before.optString("address"));
            addresses.put("natpierce",candidate.address);current.put("address",candidate.address).put("addresses",addresses);
            if(!active.getAsBoolean())return;
            storage.save(current);
            NetworkSettings.preferences(context).edit().putString("networkMode","natpierce").commit();
            PairingCoordinator.discard(context);
            context.startForegroundService(new Intent(context,SessionService.class).setAction("switch-address").putExtra("networkMode","natpierce"));
            context.sendBroadcast(new Intent(SessionService.UPDATE).setPackage(context.getPackageName()));
        }finally{candidate.cancel();}
    }
}
