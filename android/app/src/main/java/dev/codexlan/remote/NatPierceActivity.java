package dev.codexlan.remote;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.*;
import android.net.VpnService;
import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.widget.*;
import org.json.JSONObject;
import java.util.List;

/** First-party connection UI; the official app's activities are never launched. */
public final class NatPierceActivity extends Activity {
    private UiPalette palette;
    private UiKit ui;
    private LinearLayout page,computers;
    private EditText user,password,port,code,accessPassword;
    private TextView status,targetLabel;
    private Button login,refresh,manual,connect,logout;
    private JSONObject config=new JSONObject();
    private boolean busy,visible,openWhenReady;
    private String feedback="";
    private final BroadcastReceiver updates=new BroadcastReceiver(){@Override public void onReceive(Context context,Intent intent){renderStatus();}};
    @Override public void onCreate(Bundle state){
        palette=UiPalette.of(this);setTheme(palette.dark?R.style.AppTheme:R.style.AppThemeLight);super.onCreate(state);
        ui=new UiKit(this,palette);
        getWindow().setStatusBarColor(palette.background);getWindow().setNavigationBarColor(palette.background);
        getWindow().getDecorView().setSystemUiVisibility(palette.dark?0:View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR|View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        if(state!=null)openWhenReady=state.getBoolean("openWhenReady");
        try{JSONObject saved=new SecureSession(this,"natpierce").load();if(saved!=null)config=saved;}catch(Exception failure){feedback="无法读取加密账号，请重新登录";}
        ScrollView scroll=new ScrollView(this);scroll.setBackgroundColor(palette.background);page=ui.vertical();page.setPadding(ui.dp(18),ui.dp(14),ui.dp(18),ui.dp(24));page.setBackgroundColor(palette.background);scroll.addView(page);setContentView(scroll);
        page.setOnApplyWindowInsetsListener((view,insets)->{if(android.os.Build.VERSION.SDK_INT>=30){android.graphics.Insets bars=insets.getInsets(android.view.WindowInsets.Type.systemBars()|android.view.WindowInsets.Type.ime());view.setPadding(ui.dp(18)+bars.left,ui.dp(10)+bars.top,ui.dp(18)+bars.right,ui.dp(20)+bars.bottom);}return insets;});
        page.addView(ui.toolbar("皎月连",this::finish));
        page.addView(ui.text("在这里登录并连接电脑，接通后直接进入聊天。无需另外打开皎月连。",13,palette.muted));

        LinearLayout accountCard=card("账号登录");
        user=field(accountCard,"皎月连账号",false);user.setText(config.optString("username"));
        password=field(accountCard,"皎月连密码",true);password.setText(config.optString("password"));
        login=ui.button("登录 / 切换账号");accountCard.addView(login);login.setOnClickListener(v->login());
        refresh=ui.secondaryButton("刷新我的电脑列表");accountCard.addView(refresh);refresh.setOnClickListener(v->refresh());
        computers=ui.vertical();accountCard.addView(computers);

        LinearLayout targetCard=card("选择电脑或手动输入");
        code=field(targetCard,"电脑识别码",false);accessPassword=field(targetCard,"电脑访问密码（没有则留空）",true);
        manual=ui.secondaryButton("选择此识别码");targetCard.addView(manual);manual.setOnClickListener(v->{
            if(busy||NatPierceVpnService.running)return;
            String value=code.getText().toString().trim();if(value.isEmpty()||value.contains("|")||value.length()>128){feedback="请输入有效的电脑识别码";renderStatus();return;}
            choose(value,value,accessPassword.getText().toString(),false);
        });

        LinearLayout connectCard=card("连接与控制");
        targetLabel=ui.text("",15,palette.foreground);connectCard.addView(targetLabel);
        port=field(connectCard,"电脑插件端口（默认 9443）",false);port.setInputType(InputType.TYPE_CLASS_NUMBER);port.setText(String.valueOf(config.optInt("port",9443)));
        connect=ui.button("一键连接并进入聊天");connectCard.addView(connect);connect.setOnClickListener(v->connect());
        Button disconnect=ui.secondaryButton("断开内置皎月连");connectCard.addView(disconnect);disconnect.setOnClickListener(v->{openWhenReady=false;NatPierceVpnService.disconnect(this);feedback="";renderStatus();});
        logout=ui.secondaryButton("退出账号并清除本机皎月连信息");connectCard.addView(logout);logout.setOnClickListener(v->{
            if(busy||NatPierceVpnService.running){feedback="请先断开内置皎月连，等待断开完成";renderStatus();return;}
            busy=true;renderStatus();NatPierceCore.WORK.execute(()->{
                try{if(!NatPierceVpnService.running){NatPierceCore.logoutLoaded();new SecureSession(this,"natpierce").clear();ui(()->{config=new JSONObject();user.setText("");password.setText("");accessPassword.setText("");code.setText("");computers.removeAllViews();feedback="已退出并清除皎月连账号";});}}
                catch(Exception failure){progress(message(failure));}finally{ui(()->{busy=false;renderStatus();});}
            });
        });
        status=ui.text("",13,palette.accent);connectCard.addView(status);

        LinearLayout helpCard=card("说明");
        helpCard.addView(ui.text("官方内核 v"+NatPierceCore.VERSION+"。完整版已内置；轻量版首次从官网下载约 26 MB。账号仅加密保存在本机。",12,palette.muted));
        helpCard.addView(ui.text("电脑端需运行皎月连并开启“虚拟组网”，同时运行 Codex LAN 插件。初次免扫码连接还需开启电脑插件的“组网免扫码连接”；已有配对会继续校验原电脑证书。",12,palette.muted));
        helpCard.addView(ui.text("Android 同时只能使用一个 VPN。连接时，系统可能要求将当前 VPN 切换为 Codex LAN。",12,palette.muted));
        renderStatus();
    }
    private LinearLayout card(String title){
        LinearLayout box=ui.vertical();box.setPadding(ui.dp(16),ui.dp(12),ui.dp(16),ui.dp(14));box.setBackground(ui.cardSurface(28,28,28,20));
        LinearLayout.LayoutParams space=new LinearLayout.LayoutParams(-1,-2);space.topMargin=ui.dp(12);page.addView(box,space);
        TextView heading=ui.text(title,14,palette.foreground);heading.setTypeface(null,android.graphics.Typeface.BOLD);heading.setTextIsSelectable(false);box.addView(heading);
        return box;
    }
    private EditText field(LinearLayout parent,String hint,boolean secret){
        EditText input=ui.field(hint);
        input.setInputType(InputType.TYPE_CLASS_TEXT|(secret?InputType.TYPE_TEXT_VARIATION_PASSWORD:InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS));
        input.setSaveEnabled(false);parent.addView(input);return input;
    }
    private void ui(Runnable action){runOnUiThread(()->{if(!isDestroyed()&&!isFinishing())action.run();});}
    private void progress(String value){ui(()->{feedback=value;renderStatus();});}
    private static String message(Exception error){return error.getMessage()==null?"连接失败，请重试":error.getMessage();}
    private JSONObject credentials()throws Exception{
        return NatPierceProfile.credentials(config,user.getText().toString(),password.getText().toString());
    }
    private void login(){
        if(busy||NatPierceVpnService.running)return;
        final JSONObject next;try{next=credentials();}catch(Exception failure){progress(message(failure));return;}
        busy=true;feedback="正在登录…";renderStatus();
        NatPierceCore.WORK.execute(()->{
            try{
                if(NatPierceVpnService.running)throw new Exception("请先断开组网再切换账号");
                NatPierceCore core=NatPierceCore.load(this,this::progress);core.login(this,next);
                List<NatPierceProtocol.Computer> rows=NatPierceProtocol.computers(core.text("pClist"));
                ui(()->{config=next;feedback="登录成功，选择电脑后即可连接";showComputers(rows);});
            }catch(Exception failure){progress(message(failure));}
            finally{ui(()->{busy=false;renderStatus();});}
        });
    }
    private void refresh(){
        if(busy||NatPierceVpnService.running)return;
        final JSONObject next;try{next=credentials();}catch(Exception failure){progress(message(failure));return;}
        busy=true;feedback="正在刷新电脑列表…";renderStatus();
        NatPierceCore.WORK.execute(()->{
            try{
                if(NatPierceVpnService.running)throw new Exception("请先断开组网");
                NatPierceCore core=NatPierceCore.load(this,this::progress);core.login(this,next);
                List<NatPierceProtocol.Computer> rows=NatPierceProtocol.computers(core.text("pClist"));
                ui(()->{config=next;feedback=rows.isEmpty()?"列表为空，可手动输入电脑识别码":"电脑列表已刷新";showComputers(rows);});
            }catch(Exception failure){progress(message(failure));}finally{ui(()->{busy=false;renderStatus();});}
        });
    }
    private void showComputers(List<NatPierceProtocol.Computer> rows){
        computers.removeAllViews();
        for(var row:rows){Button button=ui.secondaryButton(row.name()+" · "+row.id());computers.addView(button);button.setOnClickListener(v->{if(!busy&&!NatPierceVpnService.running)choose(row.id(),row.name(),"",row.id().length()<8);});}
    }
    private void choose(String id,String name,String secret,boolean shortId){
        try{config=credentials();config.put("target",id).put("targetName",name).put("targetPassword",secret).put("shortId",shortId);feedback="已选择电脑，点击一键连接";renderStatus();}
        catch(Exception failure){progress("无法选择电脑，请重试");}
    }
    private void connect(){
        if(busy)return;
        if(NatPierceVpnService.running){
            if(NatPierceVpnService.ready)openChat();
            else if(!NatPierceVpnService.connecting){openWhenReady=true;feedback="";startConnection();}
            else progress("正在验证电脑聊天服务，请稍候");return;
        }
        try{
            JSONObject next=credentials();
            if(next.optString("target").isEmpty())throw new Exception("请先登录并选择电脑，或输入识别码");
            int selectedPort=port.getText().toString().trim().isEmpty()?9443:Integer.parseInt(port.getText().toString().trim());
            if(selectedPort<1024||selectedPort>65535)throw new Exception("电脑插件端口应为 1024–65535");
            next.put("port",selectedPort);config=next;
            new SecureSession(this,"natpierce").save(config);
            Intent permission=VpnService.prepare(this);openWhenReady=true;
            if(permission==null)startConnection();else startActivityForResult(permission,1);
        }catch(NumberFormatException invalid){progress("请输入有效的电脑插件端口");}catch(Exception failure){progress(message(failure));}
    }
    private void startConnection(){
        try{feedback="";startForegroundService(new Intent(this,NatPierceVpnService.class).setAction("connect"));renderStatus();}
        catch(Exception failure){openWhenReady=false;progress("无法启动皎月连，请重新打开应用后重试");}
    }
    private void openChat(){openWhenReady=false;startActivity(new Intent(this,MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP|Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra("networkChanged",true));finish();}
    private void renderStatus(){
        if(status==null)return;
        boolean editable=!busy&&!NatPierceVpnService.running;
        for(View view:new View[]{login,refresh,manual,logout,user,password,code,accessPassword,port})view.setEnabled(editable);
        connect.setEnabled(!busy&&(!NatPierceVpnService.running||!NatPierceVpnService.connecting||NatPierceVpnService.ready));connect.setText(NatPierceVpnService.ready?"返回聊天":NatPierceVpnService.running?NatPierceVpnService.connecting?"正在验证聊天连接…":"重试聊天连接":"一键连接并进入聊天");
        targetLabel.setText(config.optString("target").isEmpty()?"尚未选择电脑":"已选择："+config.optString("targetName",config.optString("target")));
        status.setText((feedback.isEmpty()?"":feedback+"\n")+NatPierceVpnService.state);
        if(visible&&openWhenReady&&NatPierceVpnService.ready)openChat();
    }
    @Override protected void onActivityResult(int request,int result,Intent data){super.onActivityResult(request,result,data);if(request==1){if(result==RESULT_OK)startConnection();else{openWhenReady=false;progress("未授予 VPN 权限，连接尚未启动");}}}
    @Override protected void onStart(){super.onStart();visible=true;IntentFilter filter=new IntentFilter(NatPierceVpnService.UPDATE);if(android.os.Build.VERSION.SDK_INT>=33)registerReceiver(updates,filter,RECEIVER_NOT_EXPORTED);else registerReceiver(updates,filter);renderStatus();}
    @Override protected void onStop(){visible=false;unregisterReceiver(updates);super.onStop();}
    @Override protected void onSaveInstanceState(Bundle state){state.putBoolean("openWhenReady",openWhenReady);super.onSaveInstanceState(state);}
    @Override protected void onDestroy(){UiPalette.release(this);super.onDestroy();}
}
