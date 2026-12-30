package dev.codexlan.remote;

import android.app.*;
import android.content.*;
import android.os.SystemClock;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.io.File;
import org.json.JSONArray;

public final class TransferActions extends BroadcastReceiver {
    private static final String CHANNEL="file-transfers";
    private static final Map<String,Task> tasks=new ConcurrentHashMap<>();
    // Main thread only. A delayed retry and a confirmed reconnect share one attempt.
    static final class Retry {
        private Runnable pending;
        Runnable schedule(Runnable action) {
            return pending = new Runnable() {
                @Override public void run() {
                    if (pending != this) return;
                    pending = null;
                    action.run();
                }
            };
        }
        void clear() { pending = null; }
        void connected(String expected, String computer) {
            if (pending != null && computer.equals(expected)) pending.run();
        }
    }
    static void clearStale(Context context){
        NotificationManager manager=context.getSystemService(NotificationManager.class);
        for(var entry:manager.getActiveNotifications()){
            if(CHANNEL.equals(entry.getNotification().getChannelId()))manager.cancel(entry.getTag(),entry.getId());
        }
    }
    static final class Task {
        final Context app;
        final String id,name;
        final Runnable toggle,cancel;
        volatile boolean paused;
        volatile String label="等待传输";
        long last,baseline,started;
        Task(Context context,String id,String name,Runnable toggle,Runnable cancel){
            app=context.getApplicationContext();this.id=id;this.name=name;
            this.toggle=toggle;this.cancel=cancel;
            tasks.put(id,this);
            manager().createNotificationChannel(new NotificationChannel(CHANNEL,"文件传输",NotificationManager.IMPORTANCE_LOW));
            show(label,0,true);
        }
        NotificationManager manager(){return app.getSystemService(NotificationManager.class);}
        PendingIntent action(String command){
            Intent intent=new Intent(app,TransferActions.class).setAction(command).setData(android.net.Uri.fromParts("transfer",id,null)).putExtra("id",id);
            return PendingIntent.getBroadcast(app,id.hashCode(),intent,PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
        }
        synchronized void show(String state,int percent,boolean busy){
            label=state;
            if(tasks.get(id)!=this)return;
            Notification.Builder notice=new Notification.Builder(app,CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download).setContentTitle(name)
                .setContentText(state).setOnlyAlertOnce(true).setOngoing(true)
                .setContentIntent(PendingIntent.getActivity(app,0,new Intent(app,MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP|Intent.FLAG_ACTIVITY_CLEAR_TOP),PendingIntent.FLAG_IMMUTABLE))
                .setProgress(100,percent,busy)
                .addAction(0,paused?"继续":"暂停",action("toggle")).addAction(0,"取消",action("cancel"));
            try{manager().notify(id,1,notice.build());}catch(SecurityException ignored){}
        }
        synchronized boolean progress(long bytes,long total,int retries){
            long now=SystemClock.elapsedRealtime();
            if(paused||!InteractionPriority.progressDue(now-last,bytes==total))return false;
            if(started==0||bytes<baseline){started=now;baseline=bytes;}
            last=now;
            long speed=(bytes-baseline)*1000/Math.max(1,now-started);
            int percent=total<=0?0:(int)Math.min(100,bytes*100.0/total);
            String text = progressLabel(percent, speed, total - bytes, retries);
            show(text,percent,total<=0);
            return true;
        }
        static String progressLabel(int percent, long speed, long remaining, int retries) {
            String text = percent + "%";
            if (speed > 0) {
                text += " · " + ConnectionQuality.formatRate(speed / 1024.0, 1) + " KB/s";
                if (remaining > 0) text += " · 剩 " + ((remaining + speed - 1) / speed) + " 秒";
            }
            return retries > 0 ? text + " · 重试 " + retries : text;
        }
        synchronized void pause(boolean value){
            paused=value;started=0;
            show(value?"已暂停":"正在继续",0,!value);
        }
        void finish(String state){finish(state,null,null);}
        void finishUpload(String state,File file){finish(state,file,null,id);}
        void finish(String state,File file,Object source){finish(state,file,source,"");}
        private synchronized void finish(String state,File file,Object source,String draftId){
            if(!tasks.remove(id,this))return;
            manager().cancel(id,1);
            if(state.isEmpty())return;
            SharedPreferences prefs=app.getSharedPreferences(CHANNEL,Context.MODE_PRIVATE);
            synchronized(TransferActions.class){
                JSONArray recent=history(prefs);
                JSONArray row=new JSONArray().put(state+" · "+name.replace('\n',' ')).put(file==null?"":file.getName()).put(source);
                if(!draftId.isEmpty())row.put(draftId);
                JSONArray next=new JSONArray().put(row);
                for(int i=0;i<recent.length()&&next.length()<25;i++)next.put(recent.optJSONArray(i));
                prefs.edit().putString("history",next.toString()).remove("recent").apply();
            }
        }
    }
    private static JSONArray history(SharedPreferences prefs){
        try{if(prefs.contains("history"))return new JSONArray(prefs.getString("history","[]"));}
        catch(org.json.JSONException ignored){}
        JSONArray rows=new JSONArray();
        for(String label:prefs.getString("recent","").split("\n"))if(!label.isEmpty())rows.put(new JSONArray().put(label));
        return rows;
    }
    @Override public void onReceive(Context context,Intent intent){
        Task task=tasks.get(intent.getStringExtra("id"));
        if(task==null)return;
        if("toggle".equals(intent.getAction()))task.toggle.run();
        if("cancel".equals(intent.getAction()))task.cancel.run();
    }
    static void list(UiKit ui){
        Activity activity=ui.activity;
        List<Task> snapshot=new ArrayList<>(tasks.values());
        List<String> labels=new ArrayList<>();
        for(Task task:snapshot)labels.add(task.name+"\n"+task.label);
        JSONArray recent=history(activity.getSharedPreferences(CHANNEL,Context.MODE_PRIVATE));
        for(int i=0;i<recent.length();i++){
            JSONArray row=recent.optJSONArray(i);
            labels.add(row.optString(0)+(row.optJSONObject(2)!=null?"\n点按重试":""));
        }
        if(labels.isEmpty())labels.add("暂无传输任务");
        ui.showChatDialog(new AlertDialog.Builder(activity).setTitle("传输任务").setItems(labels.toArray(new String[0]),(d,i)->{
            if(i>=snapshot.size()){
                JSONArray row=recent.optJSONArray(i-snapshot.size());
                String file=row==null?"":row.optString(1);
                if(row==null||!(activity instanceof MainActivity main))return;
                if(row.optJSONObject(2)!=null){
                    ui.showChatDialog(new AlertDialog.Builder(activity).setTitle("重新下载？")
                        .setMessage(row.optJSONObject(2).optString("name"))
                        .setPositiveButton("重试",(dialog,which)->main.retryDownload(row.optJSONObject(2)))
                        .setNegativeButton("取消",null));
                    return;
                }
                String draftId=row.optString(3);
                if(file.matches("[a-f0-9]{64}-[^/\\\\]+")){
                    File local=new File(new File(activity.getCacheDir(),"previews"),file);
                    if(local.isFile()||draftId.isEmpty()){
                        main.openCachedTransfer(local,row.optJSONArray(2));
                        return;
                    }
                }
                if(!draftId.isEmpty())main.openUpload(draftId);
                else android.widget.Toast.makeText(activity,"此记录没有可打开的文件",android.widget.Toast.LENGTH_SHORT).show();
                return;
            }
            Task task=snapshot.get(i);
            ui.showChatDialog(new AlertDialog.Builder(activity).setTitle(task.name).setMessage(task.label)
                .setPositiveButton(task.paused?"继续":"暂停",(dialog,which)->task.toggle.run())
                .setNegativeButton("取消任务",(dialog,which)->task.cancel.run()));
        }).setNeutralButton("清除记录",(d,i)->activity.getSharedPreferences(CHANNEL,Context.MODE_PRIVATE).edit().clear().apply()));
    }
}
