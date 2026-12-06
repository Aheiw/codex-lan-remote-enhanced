package dev.codexlan.remote;

import android.app.*;
import android.content.*;
import android.database.Cursor;
import android.graphics.*;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.view.*;
import android.widget.*;
import org.json.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;

/** Draft files are local immutable copies; uploading never sends a chat message. */
final class ComposeAttachments {
    static final int PICK=2412;
    private final Activity activity;
    private final java.util.function.Supplier<RemoteApi> connection;
    private final java.util.function.Supplier<String> selectedChat;
    private final Runnable changed;
    private final ExecutorService worker=Executors.newFixedThreadPool(2);
    private final ExecutorService saveWorker=Executors.newSingleThreadExecutor();
    private final java.util.concurrent.atomic.AtomicReference<String> pendingManifest=new java.util.concurrent.atomic.AtomicReference<>();
    private final java.util.concurrent.atomic.AtomicBoolean manifestWriting=new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.List<Item> items=new ArrayList<>();
    private final Set<RemoteApi> channels=ConcurrentHashMap.newKeySet();
    private final File directory;
    private LinearLayout strip;
    private volatile boolean closed;
    private String shownScope="";
    private static final class Item {
        String id,computer,chat,name,mime,serverId="",state="等待上传",error="";long size;File file;boolean working;volatile boolean removed;Bitmap thumbnail;
        LinearLayout cardView;ImageView iconView;TextView nameView,stateView;
    }
    ComposeAttachments(Activity activity,java.util.function.Supplier<RemoteApi> connection,java.util.function.Supplier<String> chat,Runnable changed){
        this.activity=activity;this.connection=connection;this.selectedChat=chat;this.changed=changed;directory=new File(activity.getFilesDir(),"attachment-drafts");directory.mkdirs();load();
    }
    private int dp(int n){return Math.round(n*activity.getResources().getDisplayMetrics().density);}
    private void ui(Runnable action){activity.runOnUiThread(()->{if(!closed&&!activity.isDestroyed())action.run();});}
    private boolean current(Item item){RemoteApi api=connection.get();return api!=null&&api.fingerprint.equals(item.computer)&&selectedChat.get().equals(item.chat);}
    private void load(){
        try{JSONObject manifest=new JSONObject(new String(java.nio.file.Files.readAllBytes(new File(directory,"manifest.json").toPath()),java.nio.charset.StandardCharsets.UTF_8));JSONArray rows=manifest.optJSONArray("items");if(rows==null)return;
            for(int i=0;i<rows.length();i++){JSONObject row=rows.getJSONObject(i);String id=row.getString("id");if(!id.matches("[a-f0-9-]{36}"))continue;File file=new File(directory,id+".bin");if(!file.isFile())continue;Item item=new Item();item.id=id;item.file=file;item.computer=row.getString("computer");item.chat=row.getString("chat");item.name=row.getString("name");item.mime=row.optString("mime","application/octet-stream");item.size=file.length();item.serverId=row.optString("serverId");item.state=item.serverId.isEmpty()?"点击重试上传":"已上传";items.add(item);}
        }catch(Exception ignored){}
    }
    private String manifestSnapshot(){
        try{JSONArray rows=new JSONArray();for(Item item:items)if(!item.removed&&item.file!=null&&item.file.isFile())rows.put(new JSONObject().put("id",item.id).put("computer",item.computer).put("chat",item.chat).put("name",item.name).put("mime",item.mime).put("serverId",item.serverId));return new JSONObject().put("items",rows).toString();}
        catch(Exception ignored){return null;}
    }
    private void writeManifest(String json){
        if(json==null)return;
        try{File temp=new File(directory,"manifest.tmp");java.nio.file.Files.write(temp.toPath(),json.getBytes(java.nio.charset.StandardCharsets.UTF_8));java.nio.file.Files.move(temp.toPath(),new File(directory,"manifest.json").toPath(),java.nio.file.StandardCopyOption.REPLACE_EXISTING);}catch(Exception ignored){}
    }
    private void save(){
        String snapshot=manifestSnapshot();if(snapshot==null)return;
        pendingManifest.set(snapshot);
        flushManifest();
    }
    private void flushManifest(){
        if(saveWorker.isShutdown()||!manifestWriting.compareAndSet(false,true))return;
        saveWorker.execute(()->{
            try{String next;while((next=pendingManifest.getAndSet(null))!=null)writeManifest(next);}
            finally{manifestWriting.set(false);if(pendingManifest.get()!=null&&!saveWorker.isShutdown())flushManifest();}
        });
    }
    void bind(LinearLayout strip){this.strip=strip;refresh();}
    void sync(){RemoteApi api=connection.get();String scope=(api==null?"":api.fingerprint)+"\n"+selectedChat.get();if(!scope.equals(shownScope))refresh();}
    boolean hasFiles(){for(Item item:items)if(!item.removed&&current(item))return true;return false;}
    boolean ready(){for(Item item:items)if(!item.removed&&current(item)&&(item.working||item.serverId.isEmpty()))return false;return true;}
    JSONArray ids(){JSONArray result=new JSONArray();for(Item item:items)if(!item.removed&&current(item)&&!item.serverId.isEmpty())result.put(item.serverId);return result;}
    void choose(){
        RemoteApi api=connection.get();String chat=selectedChat.get();if(api==null||chat.isEmpty()){Toast.makeText(activity,"请先选择会话",Toast.LENGTH_LONG).show();return;}
        new AlertDialog.Builder(activity).setTitle("添加附件").setItems(new String[]{"选择照片或图片","选择任意文件"},(dialog,index)->{
            activity.getPreferences(Context.MODE_PRIVATE).edit().putString("attachmentPickerComputer",api.fingerprint).putString("attachmentPickerChat",chat).apply();
            Intent intent=new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(index==0?"image/*":"*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE,true).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            try{activity.startActivityForResult(intent,PICK);}catch(ActivityNotFoundException error){Toast.makeText(activity,"系统文件选择器不可用",Toast.LENGTH_LONG).show();}
        }).show();
    }
    boolean result(int request,int result,Intent data){
        if(request!=PICK)return false;if(result!=Activity.RESULT_OK||data==null)return true;
        String computer=activity.getPreferences(Context.MODE_PRIVATE).getString("attachmentPickerComputer",""),chat=activity.getPreferences(Context.MODE_PRIVATE).getString("attachmentPickerChat","");
        ArrayList<Uri> uris=new ArrayList<>();if(data.getClipData()!=null){for(int i=0;i<data.getClipData().getItemCount();i++)uris.add(data.getClipData().getItemAt(i).getUri());}else if(data.getData()!=null)uris.add(data.getData());
        for(Uri uri:uris){
            try{activity.getContentResolver().takePersistableUriPermission(uri,data.getFlags()&Intent.FLAG_GRANT_READ_URI_PERMISSION);}catch(Exception ignored){}
            Item item=new Item();item.id=UUID.randomUUID().toString();item.computer=computer;item.chat=chat;item.name="文件";item.mime="application/octet-stream";item.state="正在读取文件…";item.working=true;items.add(item);
            worker.execute(()->prepare(item,uri));
        }
        if(!uris.isEmpty())refresh();
        return true;
    }
    private void prepare(Item item,Uri uri){
        File file=new File(directory,item.id+".bin");
        try{
            String name="文件",mime=activity.getContentResolver().getType(uri);
            try(Cursor cursor=activity.getContentResolver().query(uri,new String[]{OpenableColumns.DISPLAY_NAME},null,null,null)){if(cursor!=null&&cursor.moveToFirst()){int n=cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);if(n>=0&&!cursor.isNull(n))name=cursor.getString(n);}}
            long size=0;
            try(InputStream input=activity.getContentResolver().openInputStream(uri);OutputStream output=new FileOutputStream(file)){if(input==null)throw new IOException("无法读取所选文件");byte[] block=new byte[65536];int n;while((n=input.read(block))!=-1){if(closed||item.removed||Thread.currentThread().isInterrupted())throw new InterruptedIOException();size+=n;output.write(block,0,n);}}
            final String selectedName=name,selectedMime=mime==null?"application/octet-stream":mime;final long selectedSize=size;Bitmap thumbnail=thumbnail(file,selectedMime);
            activity.runOnUiThread(()->{if(closed||activity.isDestroyed()||item.removed){file.delete();return;}item.file=file;item.size=selectedSize;item.name=selectedName;item.mime=selectedMime;item.thumbnail=thumbnail;item.working=false;save();upload(item);});
        }catch(Exception error){file.delete();ui(()->{item.working=false;item.state="读取失败";item.error=error.getMessage();updateCard(item,true);});}
        finally{try{activity.getContentResolver().releasePersistableUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION);}catch(Exception ignored){}}
    }
    private Bitmap thumbnail(File file,String mime){if(!mime.startsWith("image/"))return null;try{BitmapFactory.Options bounds=new BitmapFactory.Options();bounds.inJustDecodeBounds=true;BitmapFactory.decodeFile(file.getPath(),bounds);if(bounds.outWidth<=0||bounds.outHeight<=0)return null;BitmapFactory.Options options=new BitmapFactory.Options();options.inSampleSize=1;while(bounds.outWidth/options.inSampleSize>128||bounds.outHeight/options.inSampleSize>128)options.inSampleSize*=2;return BitmapFactory.decodeFile(file.getPath(),options);}catch(Exception ignored){return null;}}
    private void upload(Item item){
        RemoteApi api=connection.get();if(item.removed||item.working)return;
        if(item.file==null||!item.file.isFile()){item.error="请移除后重新选择文件";updateCard(item,true);return;}
        if(api==null||!api.fingerprint.equals(item.computer)){item.state="等待连接原电脑";updateCard(item,true);return;}
        item.working=true;item.error="";item.state="上传中 0%";updateCard(item,true);RemoteApi channel=api.readChannel();channels.add(channel);
        worker.execute(()->{try{
            if(closed||item.removed)throw new InterruptedIOException();
            JSONObject result=channel.upload(item.file,item.chat,item.name,item.mime,item.id,new java.util.function.LongConsumer(){long last;public void accept(long bytes){long now=System.currentTimeMillis();if(now-last<200)return;last=now;ui(()->{item.state="上传中 "+(item.size==0?100:Math.min(99,(long)(100.0*bytes/item.size)))+"%";updateCard(item,false);});}});
            ui(()->{item.working=false;item.serverId=result.optString("id");item.name=result.optString("name",item.name);item.state="已上传";if(item.removed){item.file.delete();discardRemote(item);return;}save();updateCard(item,true);});
        }catch(Exception error){ui(()->{item.working=false;if(item.removed){item.file.delete();return;}item.state="上传失败 · 点击重试";item.error=error.getMessage()==null?"连接中断":error.getMessage();save();updateCard(item,true);});}
        finally{channel.cancel();channels.remove(channel);}});
    }
    private void discardRemote(Item item){RemoteApi api=connection.get();if(item.serverId.isEmpty()||api==null||!api.fingerprint.equals(item.computer))return;RemoteApi channel=api.readChannel();channels.add(channel);worker.execute(()->{try{channel.call("DELETE","/v1/upload?threadId="+java.net.URLEncoder.encode(item.chat,"UTF-8")+"&id="+item.serverId,null,null);}catch(Exception ignored){}finally{channel.cancel();channels.remove(channel);}});}
    void sent(String computer,String chat,JSONArray ids){Set<String> submitted=new HashSet<>();for(int i=0;i<ids.length();i++)submitted.add(ids.optString(i));for(Item item:new ArrayList<>(items))if(item.computer.equals(computer)&&item.chat.equals(chat)&&submitted.contains(item.serverId)){item.removed=true;if(item.file!=null)item.file.delete();items.remove(item);}save();refresh();}
    private TextView label(String value,int size){TextView view=new TextView(activity);view.setText(value);view.setTextSize(size);view.setTextColor(UiPalette.of(activity).foreground);return view;}
    private void bindItemContent(Item item,UiPalette palette){
        if(item.iconView!=null){
            if(item.thumbnail!=null){item.iconView.setImageBitmap(item.thumbnail);item.iconView.setScaleType(ImageView.ScaleType.CENTER_CROP);}
            else item.iconView.setImageDrawable(new UiIcon(item.mime.startsWith("image/")?"image":"file",palette.accent));
        }
        if(item.nameView!=null)item.nameView.setText(item.name);
        if(item.stateView!=null){
            item.stateView.setText(item.state+(item.size>0?" · "+android.text.format.Formatter.formatShortFileSize(activity,item.size):""));
            item.stateView.setTextColor(item.error.isEmpty()?palette.muted:0xffe58675);
        }
        if(item.cardView!=null)item.cardView.setContentDescription(item.name+"，"+item.state+"，"+item.error);
    }
    private void updateCard(Item item,boolean notifyReady){
        if(strip==null||item.removed||!current(item)){if(notifyReady)changed.run();return;}
        if(item.cardView==null||item.cardView.getParent()!=strip){refresh();return;}
        bindItemContent(item,UiPalette.of(activity));
        if(notifyReady)changed.run();
    }
    void refresh(){
        RemoteApi api=connection.get();shownScope=(api==null?"":api.fingerprint)+"\n"+selectedChat.get();
        for(Item item:items){item.cardView=null;item.iconView=null;item.nameView=null;item.stateView=null;}
        if(strip==null)return;strip.removeAllViews();int count=0;UiPalette palette=UiPalette.of(activity);
        for(Item item:items){if(item.removed||!current(item))continue;count++;
            LinearLayout card=new LinearLayout(activity);card.setGravity(Gravity.CENTER_VERTICAL);card.setPadding(dp(10),dp(8),dp(4),dp(8));android.graphics.drawable.GradientDrawable bg=new android.graphics.drawable.GradientDrawable();bg.setColor(palette.dark?0xff303632:0xffeaf0eb);bg.setCornerRadius(dp(12));card.setBackground(bg);LinearLayout.LayoutParams space=new LinearLayout.LayoutParams(dp(238),dp(70));space.rightMargin=dp(8);strip.addView(card,space);
            ImageView icon=new ImageView(activity);card.addView(icon,new LinearLayout.LayoutParams(dp(40),dp(40)));
            LinearLayout description=new LinearLayout(activity);description.setOrientation(LinearLayout.VERTICAL);description.setPadding(dp(8),0,0,0);TextView name=label(item.name,13);name.setSingleLine(true);name.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);description.addView(name);TextView state=label("",11);state.setMaxLines(2);description.addView(state);card.addView(description,new LinearLayout.LayoutParams(0,-2,1));
            item.cardView=card;item.iconView=icon;item.nameView=name;item.stateView=state;bindItemContent(item,palette);
            card.setOnClickListener(v->{if(!item.working&&item.serverId.isEmpty()){if(!item.error.isEmpty())Toast.makeText(activity,item.error,Toast.LENGTH_LONG).show();upload(item);}});
            ImageButton remove=new ImageButton(activity);remove.setImageDrawable(new UiIcon("close",palette.foreground));remove.setBackgroundColor(Color.TRANSPARENT);remove.setContentDescription("移除附件 "+item.name);remove.setPadding(dp(10),dp(10),dp(10),dp(10));card.addView(remove,new LinearLayout.LayoutParams(dp(40),dp(48)));remove.setOnClickListener(v->{item.removed=true;items.remove(item);if(!item.working&&item.file!=null)item.file.delete();discardRemote(item);save();refresh();});
        }
        if(strip.getParent() instanceof View)((View)strip.getParent()).setVisibility(count==0?View.GONE:View.VISIBLE);
        changed.run();
    }
    void close(){
        closed=true;strip=null;for(RemoteApi channel:channels)channel.cancel();worker.shutdownNow();
        String snapshot=manifestSnapshot();saveWorker.shutdown();
        try{saveWorker.awaitTermination(1500,TimeUnit.MILLISECONDS);}catch(InterruptedException ignored){}
        writeManifest(snapshot);
    }
}
