package dev.codexlan.remote;

import android.app.*;
import android.content.*;
import android.os.SystemClock;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public final class TransferActions extends BroadcastReceiver {
    private static final String CHANNEL="file-transfers";
    private static final Map<String,Task> tasks=new ConcurrentHashMap<>();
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
            if(paused||now-last<300&&bytes!=total)return false;
            if(started==0||bytes<baseline){started=now;baseline=bytes;}
            last=now;
            long speed=(bytes-baseline)*1000/Math.max(1,now-started);
            int percent=total<=0?0:(int)Math.min(100,bytes*100.0/total);
            String text=percent+"%"+(speed>0?String.format(Locale.ROOT," · %.1f KB/s",speed/1024.0)
                +(total>bytes?" · 剩 "+((total-bytes+speed-1)/speed)+" 秒":""):"")+(retries>0?" · 重试 "+retries:"");
            show(text,percent,total<=0);
            return true;
        }
        synchronized void pause(boolean value){
            paused=value;started=0;
            show(value?"已暂停":"正在继续",0,!value);
        }
        synchronized void finish(String state){
            if(!tasks.remove(id,this))return;
            manager().cancel(id,1);
            if(state.isEmpty())return;
            SharedPreferences prefs=app.getSharedPreferences(CHANNEL,Context.MODE_PRIVATE);
            synchronized(TransferActions.class){
                List<String> recent=new ArrayList<>(Arrays.asList(prefs.getString("recent","").split("\n")));
                recent.add(0,state+" · "+name.replace('\n',' '));
                prefs.edit().putString("recent",String.join("\n",recent.subList(0,Math.min(25,recent.size())))).apply();
            }
        }
    }
    @Override public void onReceive(Context context,Intent intent){
        Task task=tasks.get(intent.getStringExtra("id"));
        if(task==null)return;
        if("toggle".equals(intent.getAction()))task.toggle.run();
        if("cancel".equals(intent.getAction()))task.cancel.run();
    }
    static void list(Activity activity){
        List<Task> snapshot=new ArrayList<>(tasks.values());
        List<String> labels=new ArrayList<>();
        for(Task task:snapshot)labels.add(task.name+"\n"+task.label);
        String recent=activity.getSharedPreferences(CHANNEL,Context.MODE_PRIVATE).getString("recent","").trim();
        if(!recent.isEmpty())labels.addAll(Arrays.asList(recent.split("\n")));
        if(labels.isEmpty())labels.add("暂无传输任务");
        new AlertDialog.Builder(activity).setTitle("传输任务").setItems(labels.toArray(new String[0]),(d,i)->{
            if(i>=snapshot.size())return;
            Task task=snapshot.get(i);
            new AlertDialog.Builder(activity).setTitle(task.name).setMessage(task.label)
                .setPositiveButton(task.paused?"继续":"暂停",(dialog,which)->task.toggle.run())
                .setNegativeButton("取消任务",(dialog,which)->task.cancel.run()).show();
        }).setNeutralButton("清除记录",(d,i)->activity.getSharedPreferences(CHANNEL,Context.MODE_PRIVATE).edit().clear().apply()).show();
    }
}
