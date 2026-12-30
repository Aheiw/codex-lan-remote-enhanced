package dev.codexlan.remote;

import android.app.*;
import android.Manifest;
import android.content.*;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.*;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.provider.MediaStore;
import android.view.*;
import android.widget.*;
import org.json.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;

/** Files use copies and computer folders use references. Only the composer sends them. */
final class ComposeAttachments {
    static final int PICK=2412;
    static final int PICK_FOLDER=2415;
    static final int CAMERA=2413;
    static final int CAMERA_PERMISSION=2414;
    private final Activity activity;
    private final UiKit kit;
    private final ChatFiles previews;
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
    private PopupWindow pickerPopup;
    private ComputerFilePicker computerPicker;
    private volatile boolean closed;
    private Bundle pendingCamera;
    private String shownScope="";
    private boolean previewPending;
    static final class Item {
        boolean paused,waiting;
        boolean pasted;
        String pendingText;
        final TransferActions.Retry retry=new TransferActions.Retry();
        String digest="";
        TransferActions.Task task;
        String computerFileId = "";
        boolean directory;
        String computerLabel() { return directory ? "电脑文件夹" : "电脑文件"; }
        String id,computer,chat,name,mime,serverId="",state="等待上传",error="";long size;File file;boolean working;volatile boolean removed;volatile RemoteApi uploadChannel;long uploadCancellationToken;Bitmap thumbnail;
        LinearLayout cardView;ImageView iconView;TextView nameView,stateView;

        static Item pasted(String computer, String chat, String text) {
            Item item = new Item();
            item.id = UUID.randomUUID().toString();
            item.computer = computer;
            item.chat = chat;
            item.name = "粘贴文本-" + item.id.substring(0, 8) + ".txt";
            item.mime = "text/plain";
            item.pasted = true;
            item.pendingText = text;
            return item;
        }

        boolean belongsTo(String computer, String chat) {
            return !removed && this.computer.equals(computer) && this.chat.equals(chat);
        }

        boolean duplicate(Item other, String name, String digest) {
            return other != this && other.belongsTo(computer, chat) && digest.equals(other.digest)
                && (pasted && other.pasted || name.equals(other.name));
        }
    }
    ComposeAttachments(UiKit kit,ChatFiles previews,java.util.function.Supplier<RemoteApi> connection,java.util.function.Supplier<String> chat,Runnable changed){
        this.kit=kit;
        this.previews = previews;
        this.activity=kit.activity;this.connection=connection;this.selectedChat=chat;this.changed=changed;directory=new File(activity.getFilesDir(),"attachment-drafts");directory.mkdirs();load();
    }
    private int dp(int n){return Math.round(n*activity.getResources().getDisplayMetrics().density);}
    private void ui(Runnable action){activity.runOnUiThread(()->{if(!closed&&!activity.isDestroyed())action.run();});}
    private boolean current(Item item){RemoteApi api=connection.get();return api!=null&&item.belongsTo(api.fingerprint,selectedChat.get());}
    private void load(){
        try {
            String json = new String(java.nio.file.Files.readAllBytes(new File(directory,"manifest.json").toPath()),java.nio.charset.StandardCharsets.UTF_8);
            restoreItems(directory, json, items);
        } catch (Exception ignored) {}
    }
    static void restoreItems(File directory, String json, List<Item> items) throws JSONException {
        JSONArray rows = new JSONObject(json).optJSONArray("items");
        if (rows == null) return;
        for(int i=0;i<rows.length();i++){
            JSONObject row=rows.getJSONObject(i);
            String id=row.getString("id");
            if(!id.matches("[a-f0-9-]{36}"))continue;
            Item item=new Item();
            item.id=id;
            item.computer=row.getString("computer");
            item.chat=row.getString("chat");
            item.name=row.getString("name");
            item.mime=row.optString("mime","application/octet-stream");
            item.serverId=row.optString("serverId");
            item.computerFileId=row.optString("computerFileId");
            if(!item.computerFileId.isEmpty()){
                item.directory=row.optBoolean("directory");
                item.size=row.optLong("size");
                item.state=item.serverId.isEmpty()?"点击重试添加":item.computerLabel()+" · 已添加";
            }else{
                item.file=new File(directory,id+".bin");
                if(!item.file.isFile())continue;
                item.size=item.file.length();
                item.state=item.serverId.isEmpty()?"点击重试上传":"已上传";
            }
            item.paused=row.optBoolean("paused");
            item.pasted=row.optBoolean("pasted");
            item.digest=row.optString("digest");
            item.waiting=!item.paused&&item.serverId.isEmpty()&&item.file!=null;
            if(item.paused)item.state="已暂停 · 点击继续";
            items.add(item);
        }
    }
    static String manifestSnapshot(List<Item> items){
        try{
            JSONArray rows=new JSONArray();
            for(Item item:items){
                if(item.removed||item.computerFileId.isEmpty()&&(item.file==null||!item.file.isFile()))continue;
                rows.put(new JSONObject().put("id",item.id).put("computer",item.computer).put("chat",item.chat)
                    .put("name",item.name).put("mime",item.mime).put("serverId",item.serverId).put("paused",item.paused).put("digest",item.digest)
                    .put("computerFileId",item.computerFileId).put("directory",item.directory).put("size",item.size)
                    .put("pasted",item.pasted));
            }
            return new JSONObject().put("items",rows).toString();
        }
        catch(Exception ignored){return null;}
    }
    private void writeManifest(String json){
        if(json==null)return;
        try{File temp=new File(directory,"manifest.tmp");java.nio.file.Files.write(temp.toPath(),json.getBytes(java.nio.charset.StandardCharsets.UTF_8));java.nio.file.Files.move(temp.toPath(),new File(directory,"manifest.json").toPath(),java.nio.file.StandardCopyOption.REPLACE_EXISTING);}catch(Exception ignored){}
    }
    private void save(){
        String snapshot=manifestSnapshot(items);if(snapshot==null)return;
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
    void connected(String computer){
        if(!closed)for(Item item:items)item.retry.connected(item.computer,computer);
    }
    void sync(){
        RemoteApi api=connection.get();
        if(api!=null&&!closed)for(Item item:items){
            if(item.waiting&&!item.paused&&item.computer.equals(api.fingerprint))upload(item);
        }
        String scope=(api==null?"":api.fingerprint)+"\n"+selectedChat.get();
        if(!scope.equals(shownScope)){
            if(computerPicker!=null)computerPicker.dismiss();
            refresh();
        }
    }
    boolean hasFiles(){
        RemoteApi api=connection.get();
        if(api==null)return false;
        String chat=selectedChat.get();
        for(Item item:items)if(item.belongsTo(api.fingerprint,chat))return true;
        return false;
    }
    boolean transferring() {
        if (!channels.isEmpty()) return true;
        for (Item item : items) if (!item.removed && item.working) return true;
        return false;
    }
    boolean ready(){
        RemoteApi api=connection.get();
        if(api==null)return true;
        String chat=selectedChat.get();
        for(Item item:items)if(item.belongsTo(api.fingerprint,chat)&&(item.working||item.serverId.isEmpty()))return false;
        return true;
    }
    JSONArray sentFiles(JSONArray submitted) throws JSONException {
        if (submitted == null) return new JSONArray();
        RemoteApi api = connection.get();
        if (api == null) return new JSONArray();
        return sentFiles(items, api.fingerprint, selectedChat.get(), submitted, previews);
    }

    static JSONArray sentFiles(List<Item> items, String computer, String chat, JSONArray submitted,
                               ChatFiles previews) throws JSONException {
        // Hashing upload IDs only pays off when repeated scans would visit many drafts.
        int count = Math.min(submitted.length(), items.size());
        Map<String, Item> byId = null;
        if (count >= 8 && (long) count * items.size() >= 4096) {
            byId = new HashMap<>(count + count / 3 + 1);
            for (Item item : items) {
                if (item.belongsTo(computer, chat)) byId.putIfAbsent(item.serverId, item);
            }
        }
        JSONArray files = new JSONArray();
        for (int i = 0; i < submitted.length(); i++) {
            String id = submitted.getString(i);
            Item item = byId == null ? firstUpload(items, computer, chat, id) : byId.get(id);
            if (item == null) continue;
            String kind = item.directory ? "directory" : item.mime.startsWith("image/") ? "image" : "document";
            files.put(new JSONObject().put("uploadId", id).put("name", item.name)
                .put("kind", kind).put("pendingSync", true));
            if (item.thumbnail != null) previews.rememberThumbnail(id, item.thumbnail);
        }
        return files;
    }

    private static Item firstUpload(List<Item> items, String computer, String chat, String id) {
        for (Item item : items) {
            if (id.equals(item.serverId) && item.belongsTo(computer, chat)) return item;
        }
        return null;
    }

    JSONArray ids(){
        JSONArray result=new JSONArray();
        RemoteApi api=connection.get();
        if(api==null)return result;
        String chat=selectedChat.get();
        for(Item item:items)if(item.belongsTo(api.fingerprint,chat)&&!item.serverId.isEmpty())result.put(item.serverId);
        return result;
    }
    void choose(View anchor, PastedText.Selection selection, Runnable attachText){
        RemoteApi api=connection.get();String chat=selectedChat.get();if(api==null||chat.isEmpty()){Toast.makeText(activity,"请先选择会话",Toast.LENGTH_LONG).show();return;}
        if(pickerPopup!=null){pickerPopup.dismiss();pickerPopup=null;}
        UiPalette palette=UiPalette.of(activity);
        LinearLayout panel=new LinearLayout(activity);panel.setOrientation(LinearLayout.VERTICAL);panel.setPadding(dp(8),dp(8),dp(8),dp(8));
        android.graphics.drawable.GradientDrawable shape=new android.graphics.drawable.GradientDrawable();
        shape.setColor(palette.dark?Color.rgb(34,36,36):Color.rgb(252,253,252));
        shape.setCornerRadius(dp(20));
        shape.setStroke(Math.max(1,dp(1)),palette.dark?Color.rgb(56,58,57):Color.rgb(222,227,224));
        panel.setBackground(shape);panel.setClipToOutline(true);

        TextView heading=label("添加附件",12);heading.setTextColor(palette.muted);heading.setPadding(dp(12),dp(6),dp(12),dp(6));panel.addView(heading);
        final Dialog[] fallbackDialog={null};
        Runnable closePicker=()->{if(pickerPopup!=null){pickerPopup.dismiss();pickerPopup=null;}if(fallbackDialog[0]!=null){fallbackDialog[0].dismiss();fallbackDialog[0]=null;}};

        if (selection != null) {
            panel.addView(pickerRow(palette, "edit", selection.whole() ? "输入框全文转为附件" : "选中文字转为附件",
                "保存为 .txt 并上传到当前电脑", true, v -> {
                    closePicker.run();
                    attachText.run();
                }));
        }
        panel.addView(pickerRow(palette,"camera","拍照","使用相机拍摄一张图片",false,v->{
            closePicker.run();takePhoto(api.fingerprint, chat);
        }));
        panel.addView(pickerRow(palette,"image","照片与图片","从相册选取一张或多张图片",false,v->{
            closePicker.run();launchPicker(api.fingerprint,chat,"image/*");
        }));
        panel.addView(pickerRow(palette,"file","文件与文档","从手机选择代码、PDF、表格等",false,v->{
            closePicker.run();launchPicker(api.fingerprint,chat,"*/*");
        }));
        panel.addView(pickerRow(palette,"folder","手机文件夹","打包为 ZIP 上传",false,v->{
            closePicker.run();
            activity.getPreferences(Context.MODE_PRIVATE).edit().putString("attachmentPickerComputer",api.fingerprint).putString("attachmentPickerChat",chat).apply();
            try{activity.startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE),PICK_FOLDER);}
            catch(ActivityNotFoundException e){Toast.makeText(activity,"文件夹选择器不可用",Toast.LENGTH_SHORT).show();}
        }));
        panel.addView(pickerRow(palette,"desktop","电脑文件","选择电脑上的文件或文件夹",false,v->{
            closePicker.run();
            computerPicker=new ComputerFilePicker(activity,api,chat,worker,selected->addComputerFiles(api,chat,selected),selected->previews.downloadSelection(api,chat,selected));
            computerPicker.show();
        }));

        ScrollView scroll=new ScrollView(activity);
        scroll.addView(panel);
        if(anchor!=null){
            pickerPopup=AnchoredMenu.show(activity,anchor,scroll,dp(276),false);
            pickerPopup.setOnDismissListener(()->pickerPopup=null);
        }else{
            Dialog dialog=new Dialog(activity);dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);dialog.setContentView(scroll);
            if(dialog.getWindow()!=null){dialog.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));dialog.getWindow().setLayout(dp(290),-2);}
            fallbackDialog[0]=dialog;dialog.show();
        }
    }
    private void addComputerFiles(RemoteApi api,String chat,Collection<JSONObject> selected){
        RemoteApi active=connection.get();
        if(closed||active==null||!api.fingerprint.equals(active.fingerprint)||!chat.equals(selectedChat.get())){
            Toast.makeText(activity,"会话已切换，请重新选择文件",Toast.LENGTH_LONG).show();
            return;
        }
        List<Item> added=new ArrayList<>();
        Set<String> existing=new HashSet<>();
        for(Item item:items)if(item.belongsTo(api.fingerprint,chat))existing.add(item.computerFileId);
        for(JSONObject entry:selected){
            String id=entry.optString("id");
            if(!existing.add(id))continue;
            Item item=new Item();
            item.id=UUID.randomUUID().toString();
            item.computer=api.fingerprint;
            item.chat=chat;
            item.computerFileId=id;
            item.name=entry.optString("name");
            item.directory=entry.optBoolean("directory");
            item.mime=item.directory?"inode/directory":"application/octet-stream";
            item.state="正在添加"+item.computerLabel()+"…";
            added.add(item);
        }
        if(added.isEmpty()){
            Toast.makeText(activity,"所选内容已在草稿中",Toast.LENGTH_SHORT).show();
            return;
        }
        items.addAll(added);
        save();
        refresh();
        for(Item item:added)upload(item);
    }
    private View pickerRow(UiPalette palette,String iconName,String titleText,String subtitleText,boolean highlight,View.OnClickListener click){
        LinearLayout row=new LinearLayout(activity);row.setGravity(Gravity.CENTER_VERTICAL);row.setPadding(dp(10),dp(10),dp(10),dp(10));
        android.graphics.drawable.GradientDrawable base=new android.graphics.drawable.GradientDrawable();base.setColor(Color.TRANSPARENT);base.setCornerRadius(dp(14));
        android.graphics.drawable.GradientDrawable mask=new android.graphics.drawable.GradientDrawable();mask.setColor(Color.WHITE);mask.setCornerRadius(dp(14));
        row.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(palette.dark?0x22ffffff:0x14000000),base,mask));

        ImageView icon=new ImageView(activity);icon.setImageDrawable(new UiIcon(iconName,palette.accent));icon.setPadding(dp(9),dp(9),dp(9),dp(9));
        android.graphics.drawable.GradientDrawable tile=new android.graphics.drawable.GradientDrawable();
        tile.setColor(highlight?(palette.dark?Color.rgb(42,63,52):Color.rgb(219,236,226)):(palette.dark?Color.rgb(47,50,49):Color.rgb(236,242,238)));
        tile.setCornerRadius(dp(12));icon.setBackground(tile);
        row.addView(icon,new LinearLayout.LayoutParams(dp(40),dp(40)));

        LinearLayout texts=new LinearLayout(activity);texts.setOrientation(LinearLayout.VERTICAL);texts.setPadding(dp(12),0,dp(4),0);
        TextView title=label(titleText,14);title.setTypeface(null,Typeface.BOLD);texts.addView(title);
        TextView subtitle=label(subtitleText,12);subtitle.setTextColor(highlight?palette.accent:palette.muted);subtitle.setPadding(0,dp(2),0,0);texts.addView(subtitle);
        row.addView(texts,new LinearLayout.LayoutParams(0,-2,1));
        row.setContentDescription(titleText+"，"+subtitleText);
        row.setOnClickListener(click);
        return row;
    }
    private void launchPicker(String computer,String chat,String mime){
        activity.getPreferences(Context.MODE_PRIVATE).edit().putString("attachmentPickerComputer",computer).putString("attachmentPickerChat",chat).apply();
        Intent intent=new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(mime).putExtra(Intent.EXTRA_ALLOW_MULTIPLE,true).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try{activity.startActivityForResult(intent,PICK);}catch(ActivityNotFoundException error){Toast.makeText(activity,"系统文件选择器不可用",Toast.LENGTH_LONG).show();}
    }
    void saveCameraState(Bundle state) {
        if (pendingCamera != null) state.putBundle("pendingCamera", new Bundle(pendingCamera));
    }

    void restoreCameraState(Bundle state) {
        pendingCamera = state.getBundle("pendingCamera");
    }

    private void takePhoto(String computer, String chat) {
        if (pendingCamera != null) return;
        pendingCamera = new Bundle();
        pendingCamera.putString("computer", computer);
        pendingCamera.putString("chat", chat);
        if (activity.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            activity.requestPermissions(new String[]{Manifest.permission.CAMERA}, CAMERA_PERMISSION);
            return;
        }
        launchCamera();
    }

    private void launchCamera() {
        File root = new File(activity.getCacheDir(), "camera");
        File target;
        try {
            if (!root.isDirectory() && !root.mkdirs() && !root.isDirectory()) throw new IOException();
            target = File.createTempFile("camera-", ".jpg", root);
        } catch (IOException error) {
            pendingCamera = null;
            Toast.makeText(activity, "无法准备拍照缓存", Toast.LENGTH_LONG).show();
            return;
        }
        pendingCamera.putString("file", target.getName());
        Uri output = PreviewProvider.cameraUri(activity, target.getName());
        Intent intent = new Intent(MediaStore.ACTION_IMAGE_CAPTURE)
            .putExtra(MediaStore.EXTRA_OUTPUT, output)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        intent.setClipData(ClipData.newRawUri("拍照", output));
        try {
            activity.startActivityForResult(intent, CAMERA);
        } catch (RuntimeException error) {
            pendingCamera = null;
            target.delete();
            String message = error instanceof ActivityNotFoundException ? "手机没有可用的相机应用" : "无法打开相机";
            Toast.makeText(activity, message, Toast.LENGTH_LONG).show();
        }
    }

    boolean permissionResult(int request, int[] results) {
        if (request != CAMERA_PERMISSION) return false;
        if (pendingCamera == null || pendingCamera.containsKey("file")) return true;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            launchCamera();
        } else {
            pendingCamera = null;
            Toast.makeText(activity, "未开启相机权限，无法拍照", Toast.LENGTH_LONG).show();
        }
        return true;
    }

    private void cameraResult(int result) {
        Bundle request = pendingCamera;
        pendingCamera = null;
        if (request == null || !request.containsKey("file")) return;
        File capture = new File(new File(activity.getCacheDir(), "camera"), request.getString("file"));
        if (result != Activity.RESULT_OK || capture.length() == 0) {
            capture.delete();
            if (result == Activity.RESULT_OK) Toast.makeText(activity, "没有得到拍摄的图片", Toast.LENGTH_LONG).show();
            return;
        }
        RemoteApi api = connection.get();
        if (api == null || !api.fingerprint.equals(request.getString("computer"))
                || !selectedChat.get().equals(request.getString("chat"))) {
            capture.delete();
            Toast.makeText(activity, "会话已切换，请重新拍照", Toast.LENGTH_LONG).show();
            return;
        }
        Uri uri = PreviewProvider.cameraUri(activity, capture.getName());
        if (!addUris(Collections.singletonList(uri), capture::delete)) capture.delete();
    }
    boolean addUris(List<Uri> uris,Runnable onEachDone){
        if(uris==null||uris.isEmpty())return false;
        RemoteApi api=connection.get();String chat=selectedChat.get();
        if(api==null||chat.isEmpty()){Toast.makeText(activity,"请先选择会话",Toast.LENGTH_LONG).show();return false;}
        boolean added=false;
        for(Uri uri:uris){
            if(uri==null)continue;
            Item item=new Item();item.id=UUID.randomUUID().toString();item.computer=api.fingerprint;item.chat=chat;item.name="图片";item.mime="image/png";item.state="正在读取图片…";item.working=true;items.add(item);
            worker.execute(()->prepare(item,uri,onEachDone));
            added=true;
        }
        if(added)refresh();
        return added;
    }
    static boolean canPasteText(JSONObject shown, JSONObject latest, String computer, String chat) {
        if (shown == null || !chat.equals(shown.opt("id")) || !shown.optBoolean("writable")
                || latest == null || !latest.optBoolean("online") || !chat.equals(latest.opt("selectedThreadId"))
                || !ChatCatalog.contains(latest, computer, chat)) return false;
        JSONArray threads = latest.optJSONArray("threads");
        for (int i = 0; threads != null && i < threads.length(); i++) {
            JSONObject row = threads.optJSONObject(i);
            if (row != null && chat.equals(row.opt("id"))) return row.optBoolean("writable");
        }
        return false;
    }

    boolean addPastedText(String text, JSONObject shown, JSONObject latest, Runnable saved) {
        RemoteApi api = connection.get();
        String chat = selectedChat.get();
        if (closed || api == null || !canPasteText(shown, latest, api.fingerprint, chat)) return false;
        Item item = Item.pasted(api.fingerprint, chat, text);
        items.add(item);
        prepareText(item, saved);
        refresh();
        View card = item.cardView;
        if (card != null) card.post(() -> {
            if (card == item.cardView && card.isShown() && current(item))
                card.requestRectangleOnScreen(new Rect(0, 0, card.getWidth(), card.getHeight()), true);
        });
        return true;
    }

    private void prepareText(Item item, Runnable saved) {
        item.working = true;
        item.state = "正在保存文本…";
        item.error = "";
        String text = item.pendingText;
        worker.execute(() -> {
            File file = new File(directory, item.id + ".bin");
            try {
                String checksum = PastedText.write(file, text, () -> closed || item.removed);
                prepared(item, file, item.name, item.mime, file.length(), checksum, saved);
            } catch (Exception error) {
                ui(() -> {
                    if (item.removed) return;
                    item.working = false;
                    item.state = "保存失败 · 点击重试";
                    item.error = "无法保存粘贴文本";
                    updateCard(item, true);
                });
            }
        });
    }

    boolean result(int request,int result,Intent data){
        if (request == CAMERA) {
            cameraResult(result);
            return true;
        }
        if(request!=PICK&&request!=PICK_FOLDER)return false;if(result!=Activity.RESULT_OK||data==null)return true;
        String computer=activity.getPreferences(Context.MODE_PRIVATE).getString("attachmentPickerComputer",""),chat=activity.getPreferences(Context.MODE_PRIVATE).getString("attachmentPickerChat","");
        ArrayList<Uri> uris=new ArrayList<>();if(data.getClipData()!=null){for(int i=0;i<data.getClipData().getItemCount();i++)uris.add(data.getClipData().getItemAt(i).getUri());}else if(data.getData()!=null)uris.add(data.getData());
        for(Uri uri:new LinkedHashSet<>(uris)){
            try{activity.getContentResolver().takePersistableUriPermission(uri,data.getFlags()&Intent.FLAG_GRANT_READ_URI_PERMISSION);}catch(Exception ignored){}
            Item item=new Item();item.id=UUID.randomUUID().toString();item.computer=computer;item.chat=chat;item.name="文件";item.mime="application/octet-stream";item.state="正在读取文件…";item.working=true;items.add(item);
            if(request==PICK_FOLDER)worker.execute(()->{
                File file=new File(directory,item.id+".bin");
                try{
                    FolderTransfer.pack(activity.getContentResolver(),uri,file,()->item.removed||closed);
                    ui(()->{
                        if(item.removed){file.delete();return;}
                        item.name="手机文件夹.zip";item.mime="application/zip";item.file=file;
                        item.size=file.length();item.working=false;save();upload(item);
                    });
                }catch(Exception error){
                    file.delete();ui(()->{item.working=false;item.state="文件夹读取失败";item.error=error.toString();updateCard(item,true);});
                }finally{try{activity.getContentResolver().releasePersistableUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION);}catch(Exception ignored){}}
            });
            else worker.execute(()->prepare(item,uri,null));
        }
        if(!uris.isEmpty())refresh();
        return true;
    }
    private static String detectRasterExt(File file){
        byte[] head=new byte[16];
        try(InputStream in=new FileInputStream(file)){
            int total=0,n;while(total<head.length&&(n=in.read(head,total,head.length-total))>0)total+=n;
            if(total>=8&&(head[0]&255)==137&&head[1]=='P'&&head[2]=='N'&&head[3]=='G'&&head[4]==13&&head[5]==10&&head[6]==26&&head[7]==10)return "png";
            if(total>=3&&(head[0]&255)==255&&(head[1]&255)==216&&(head[2]&255)==255)return "jpg";
            if(total>=6&&head[0]=='G'&&head[1]=='I'&&head[2]=='F'&&head[3]=='8'&&(head[4]=='7'||head[4]=='9')&&head[5]=='a')return "gif";
            if(total>=12&&head[0]=='R'&&head[1]=='I'&&head[2]=='F'&&head[3]=='F'&&head[8]=='W'&&head[9]=='E'&&head[10]=='B'&&head[11]=='P')return "webp";
        }catch(Exception ignored){}
        return null;
    }
    private static String mimeForExt(String ext){
        switch(ext){
            case "png":return "image/png";
            case "jpg":return "image/jpeg";
            case "gif":return "image/gif";
            case "webp":return "image/webp";
            default:return "application/octet-stream";
        }
    }
    private static boolean hasMatchingExt(String name,String ext){
        String lower=name.toLowerCase(Locale.ROOT);
        if("jpg".equals(ext))return lower.endsWith(".jpg")||lower.endsWith(".jpeg");
        return lower.endsWith("."+ext);
    }
    static void cancelUploadChannels(Iterable<Item> items,String computer){
        if(computer==null||computer.isEmpty())return;
        for(Item item:items){
            if(item==null||!computer.equals(item.computer))continue;
            RemoteApi channel=item.uploadChannel;
            if(channel!=null)channel.cancel();
        }
    }
    void cancelUploadsForComputer(String computer){cancelUploadChannels(items,computer);}
    private void prepare(Item item,Uri uri,Runnable onDone){
        File file=new File(directory,item.id+".bin");
        try{
            String name=item.name!=null&&!item.name.isEmpty()?item.name:"文件",mime=activity.getContentResolver().getType(uri);
            try(Cursor cursor=activity.getContentResolver().query(uri,new String[]{OpenableColumns.DISPLAY_NAME},null,null,null)){if(cursor!=null&&cursor.moveToFirst()){int n=cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);if(n>=0&&!cursor.isNull(n)&&!cursor.getString(n).trim().isEmpty())name=cursor.getString(n).trim();}}
            long size=0;
            java.security.MessageDigest digest=java.security.MessageDigest.getInstance("SHA-256");
            try(InputStream input=activity.getContentResolver().openInputStream(uri);
                OutputStream output=new java.security.DigestOutputStream(new FileOutputStream(file),digest)){
                if(input==null)throw new IOException("无法读取所选文件");
                byte[] block=new byte[65536];int n;
                while((n=input.read(block))!=-1){
                    InteractionPriority.yieldTransfer();
                    if(closed||item.removed||Thread.currentThread().isInterrupted())throw new InterruptedIOException();
                    size+=n;output.write(block,0,n);
                }
            }
            String checksum=Digests.hex(digest.digest());
            String detectedExt=detectRasterExt(file);
            if(detectedExt!=null){
                mime=mimeForExt(detectedExt);
                if("文件".equals(name)||"图片".equals(name))name="clipboard-"+(System.currentTimeMillis()%100000)+"."+detectedExt;
                else if(!hasMatchingExt(name,detectedExt))name=name+"."+detectedExt;
            }
            prepared(item,file,name,mime==null?"application/octet-stream":mime,size,checksum);
        }catch(Exception error){file.delete();ui(()->{item.working=false;item.state="读取失败";item.error=Objects.toString(error.getMessage(),"无法读取所选文件");updateCard(item,true);});}
        finally{
            try{activity.getContentResolver().releasePersistableUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION);}catch(Exception ignored){}
            if(onDone!=null)try{onDone.run();}catch(Exception ignored){}
        }
    }
    private void prepared(Item item, File file, String name, String mime, long size, String checksum) {
        prepared(item, file, name, mime, size, checksum, null);
    }
    private void prepared(Item item, File file, String name, String mime, long size, String checksum, Runnable saved) {
        // Serialize duplicate checks with removal, send confirmation and other completed copies.
        activity.runOnUiThread(() -> {
            item.pendingText = null;
            if (closed || activity.isDestroyed() || item.removed) { file.delete(); return; }
            if (items.stream().anyMatch(other -> item.duplicate(other, name, checksum))) {
                file.delete();
                items.remove(item);
                refresh();
                if (current(item)) Toast.makeText(activity,"草稿中已有相同文件",Toast.LENGTH_SHORT).show();
                return;
            }
            item.digest = checksum;
            item.file = file;
            item.size = size;
            item.name = name;
            item.mime = mime;
            item.working = false;
            save();
            if (saved != null && current(item)) saved.run();
            upload(item);
            if (mime.startsWith("image/")) worker.execute(() -> {
                Bitmap preview = thumbnail(file, mime);
                ui(() -> {
                    if (!item.removed && item.file == file) item.thumbnail = preview;
                    updateCard(item, false);
                });
            });
        });
    }
    private Bitmap thumbnail(File file,String mime){if(!mime.startsWith("image/"))return null;try{BitmapFactory.Options bounds=new BitmapFactory.Options();bounds.inJustDecodeBounds=true;BitmapFactory.decodeFile(file.getPath(),bounds);if(bounds.outWidth<=0||bounds.outHeight<=0)return null;BitmapFactory.Options options=new BitmapFactory.Options();options.inSampleSize=1;while(bounds.outWidth/options.inSampleSize>128||bounds.outHeight/options.inSampleSize>128)options.inSampleSize*=2;return BitmapFactory.decodeFile(file.getPath(),options);}catch(Exception ignored){return null;}}
    private void toggle(Item item){
        if(item.removed||!item.serverId.isEmpty())return;
        item.retry.clear();
        item.paused=!item.paused;
        if(item.task!=null)item.task.pause(item.paused);
        item.waiting=!item.paused;
        if(item.paused){
            item.state="已暂停 · 点击继续";
            RemoteApi channel=item.uploadChannel;
            if(channel!=null)CompletableFuture.runAsync(channel::cancel);
        }else upload(item);
        save();updateCard(item,true);
    }
    private void upload(Item item){
        if(closed||item.paused||!item.serverId.isEmpty())return;
        RemoteApi api=connection.get();if(item.removed||item.working)return;
        item.retry.clear();
        item.waiting=false;
        boolean remote=!item.computerFileId.isEmpty();
        if(!remote&&(item.file==null||!item.file.isFile())){item.error="请移除后重新选择文件";updateCard(item,true);return;}
        if(api==null||!api.fingerprint.equals(item.computer)){item.waiting=true;item.state="等待连接原电脑";updateCard(item,true);return;}
        if(!remote&&item.task==null)item.task=new TransferActions.Task(activity,item.id,"上传 · "+item.name,()->toggle(item),()->removeAttachment(item));
        item.working=true;item.error="";item.state=remote?"正在添加"+item.computerLabel()+"…":"上传中 0%";updateCard(item,true);RemoteApi channel=api.readChannel();channels.add(channel);
        if(!remote){item.uploadChannel=channel;item.uploadCancellationToken=channel.cancellationToken();}
        worker.execute(()->{try{
            InteractionPriority.yieldTransfer();
            if(closed||item.removed||Thread.currentThread().isInterrupted()||!remote&&item.task.paused)throw new InterruptedIOException();
            JSONObject result;
            if(remote){
                JSONObject request=new JSONObject().put("threadId",item.chat).put("id",item.computerFileId);
                result=channel.call("POST","/v1/computer-files/attach",request,item.id,8000,180000).getJSONObject("file");
            }else{
                TransferActions.Task task=item.task;
                result=channel.uploadResumable(item.file,item.chat,item.name,item.mime,item.id,item.digest,item.uploadCancellationToken,(bytes,retries)->{
                    if(!task.progress(bytes,item.size,retries))return;
                    ui(()->{if(!item.paused&&!item.removed){item.state="上传中 "+task.label;updateCard(item,false);}});
                });
            }
            String serverId=result.getString("id");
            ui(()->{
                item.working=false;
                item.paused=false;item.waiting=false;
                item.serverId=serverId;
                item.name=result.optString("name",item.name);
                if(item.task!=null)item.task.finishUpload("完成",previews.uploadPreview(item.file,item.name));
                item.mime=result.optString("mime",item.mime);
                item.directory=remote&&"directory".equals(result.optString("kind"));
                if(remote&&!item.directory&&!"image".equals(result.optString("kind")))item.mime="application/octet-stream";
                item.size=result.optLong("size",item.size);
                item.state=remote?item.computerLabel()+" · 已添加":"已上传";
                if(item.removed){if(item.file!=null)item.file.delete();discardRemote(item);return;}
                save();updateCard(item,true);
            });
        }catch(Exception error){ui(()->{
            item.working=false;
            if(item.removed){if(item.file!=null)item.file.delete();return;}
            if(item.paused){item.state="已暂停 · 点击继续";save();updateCard(item,true);return;}
            if(!remote&&(item.waiting||error instanceof IOException && ReconnectPolicy.retryUpload(error))){
                item.state="等待网络恢复 · 点击重试";
                item.task.show(item.state,0,false);
                activity.getWindow().getDecorView().postDelayed(item.retry.schedule(()->upload(item)),5000);
                save();updateCard(item,true);return;
            }
            if(item.task!=null){item.task.finishUpload("失败",null);item.task=null;}
            item.state=remote?"添加失败 · 点击重试":"上传失败 · 点击重试";
            item.error=error.getMessage()==null?"连接中断":error.getMessage();
            save();updateCard(item,true);
        });}
        finally{channel.cancel();if(item.uploadChannel==channel)item.uploadChannel=null;channels.remove(channel);}});
    }
    void openUpload(String id){
        for(Item item:items){
            if(item.removed||!id.equals(item.id)||item.file==null)continue;
            if(!item.serverId.isEmpty())previews.openDraft(item.file,item.name);
            else if(item.working||item.paused)Toast.makeText(activity,item.state,Toast.LENGTH_SHORT).show();
            else kit.showChatDialog(new AlertDialog.Builder(activity).setTitle(item.name).setMessage(item.error)
                .setPositiveButton("重试上传",(d,w)->upload(item)).setNegativeButton("关闭",null));
            return;
        }
        Toast.makeText(activity,"草稿和预览缓存已移除",Toast.LENGTH_SHORT).show();
    }
    private void discardRemote(Item item){RemoteApi api=connection.get();if(item.serverId.isEmpty()||api==null||!api.fingerprint.equals(item.computer))return;RemoteApi channel=api.readChannel();channels.add(channel);worker.execute(()->{try{channel.call("DELETE","/v1/upload?threadId="+java.net.URLEncoder.encode(item.chat,"UTF-8")+"&id="+item.serverId,null,null);}catch(Exception ignored){}finally{channel.cancel();channels.remove(channel);}});}
    static List<Item> takeSent(List<Item> items, String computer, String chat, JSONArray ids) {
        Set<String> submitted=new HashSet<>();
        for(int i=0;i<ids.length();i++)submitted.add(ids.optString(i));
        List<Item> sent = new ArrayList<>();
        for(Iterator<Item> iterator = items.iterator(); iterator.hasNext();){
            Item item = iterator.next();
            if(!item.belongsTo(computer,chat)||item.serverId.isEmpty()||!submitted.contains(item.serverId))continue;
            item.removed=true;
            iterator.remove();
            sent.add(item);
        }
        return sent;
    }
    void sent(String computer,String chat,JSONArray ids){
        for(Item item:takeSent(items,computer,chat,ids)){
            if(item.file!=null)previews.retainSentUpload(item.file,item.name);
        }
        save();refresh();
    }
    private TextView label(String value,int size){TextView view=new TextView(activity);view.setText(value);view.setTextSize(size);view.setTextColor(UiPalette.of(activity).foreground);return view;}
    private void bindItemContent(Item item,UiPalette palette){
        if(item.iconView!=null){
            if(item.thumbnail!=null){item.iconView.setImageBitmap(item.thumbnail);item.iconView.setScaleType(ImageView.ScaleType.CENTER_CROP);}
            else item.iconView.setImageDrawable(new UiIcon(item.directory?"folder":item.mime.startsWith("image/")?"image":"file",palette.accent));
        }
        if(item.nameView!=null)item.nameView.setText(item.name);
        if(item.stateView!=null){
            String hint=!item.serverId.isEmpty()&&item.mime.startsWith("image/")?" · 点击预览":"";
            item.stateView.setText(item.state+hint+(item.size>0?" · "+android.text.format.Formatter.formatShortFileSize(activity,item.size):""));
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
    private void removeAttachment(Item item){
        if(item.removed)return;
        item.removed=true;
        item.retry.clear();
        if(item.task!=null)item.task.finish("取消");
        RemoteApi uploadChannel=item.uploadChannel;
        if(uploadChannel!=null)CompletableFuture.runAsync(uploadChannel::cancel);
        items.remove(item);
        if(!item.working&&item.file!=null)item.file.delete();
        discardRemote(item);
        save();
        refresh();
    }
    private Bitmap readImage(Item item,RemoteApi api)throws Exception{
        if(item.file!=null)return ChatFiles.decode(item.file,2400);
        File preview=File.createTempFile("draft-preview-",".tmp",activity.getCacheDir());
        RemoteApi channel=api.readChannel();
        channels.add(channel);
        try{
            if(closed||item.removed)return null;
            channel.downloadTo(preview,item.chat,item.serverId,true);
            return ChatFiles.decode(preview,2400);
        }finally{
            channels.remove(channel);
            channel.cancel();
            preview.delete();
        }
    }
    private void previewImage(Item item){
        if(previewPending||closed||!current(item))return;
        RemoteApi api=connection.get();
        previewPending=true;
        if(item.file==null)Toast.makeText(activity,"正在读取电脑图片…",Toast.LENGTH_SHORT).show();
        worker.execute(()->{
            Bitmap decoded;
            try{decoded=readImage(item,api);}
            catch(Exception error){decoded=null;}
            Bitmap bitmap=decoded;
            ui(()->{
                previewPending=false;
                if(item.removed||!current(item)||activity.isFinishing())return;
                if(bitmap==null){
                    Toast.makeText(activity,"无法读取图片，请重新选择",Toast.LENGTH_SHORT).show();
                    return;
                }
                String size = android.text.format.Formatter.formatShortFileSize(activity, item.size);
                previews.draftImage(item.name + " · " + size, bitmap, () -> removeAttachment(item));
            });
        });
    }
    private void uploadError(Item item) {
        kit.showChatDialog(new AlertDialog.Builder(activity).setTitle(item.mime.startsWith("image/")?"原图上传失败":"文件上传失败")
            .setMessage(item.error)
            .setPositiveButton("重试", (dialog, which) -> upload(item))
            .setNegativeButton("关闭", null)
            .setNeutralButton("复制错误详情", (dialog, which) -> {
                ClipboardManager clipboard = activity.getSystemService(ClipboardManager.class);
                clipboard.setPrimaryClip(ClipData.newPlainText("附件上传错误", item.error));
            }));
    }
    void refresh(){
        RemoteApi api=connection.get();String chat=selectedChat.get();
        String computer=api==null?"":api.fingerprint;
        shownScope=computer+"\n"+chat;
        for(Item item:items){item.cardView=null;item.iconView=null;item.nameView=null;item.stateView=null;}
        if(strip==null)return;strip.removeAllViews();int count=0;UiPalette palette=UiPalette.of(activity);
        for(Item item:items){if(api==null||!item.belongsTo(computer,chat))continue;count++;
            LinearLayout card=new LinearLayout(activity);card.setGravity(Gravity.CENTER_VERTICAL);card.setPadding(dp(10),dp(8),dp(4),dp(8));android.graphics.drawable.GradientDrawable bg=new android.graphics.drawable.GradientDrawable();bg.setColor(palette.dark?0xff303632:0xffeaf0eb);bg.setCornerRadius(dp(12));card.setBackground(bg);LinearLayout.LayoutParams space=new LinearLayout.LayoutParams(dp(238),dp(70));space.rightMargin=dp(8);strip.addView(card,space);
            ImageView icon=new ImageView(activity);card.addView(icon,new LinearLayout.LayoutParams(dp(40),dp(40)));
            LinearLayout description=new LinearLayout(activity);description.setOrientation(LinearLayout.VERTICAL);description.setPadding(dp(8),0,0,0);TextView name=label(item.name,13);name.setSingleLine(true);name.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);description.addView(name);TextView state=label("",11);state.setMaxLines(2);description.addView(state);card.addView(description,new LinearLayout.LayoutParams(0,-2,1));
            item.cardView=card;item.iconView=icon;item.nameView=name;item.stateView=state;bindItemContent(item,palette);
            card.setOnClickListener(v->{
                if(item.removed)return;
                if(item.paused||item.working&&item.task!=null){toggle(item);return;}
                if(item.working)return;
                if(item.pendingText!=null){prepareText(item, null);updateCard(item,true);return;}
                if(item.serverId.isEmpty()){
                    if(!item.error.isEmpty()&&item.file!=null)uploadError(item);
                    else {if(!item.error.isEmpty())Toast.makeText(activity,item.error,Toast.LENGTH_LONG).show();upload(item);}
                }else if(item.mime.startsWith("image/")){
                    previewImage(item);
                }else if(item.file!=null)previews.openDraft(item.file,item.name);
            });
            ImageButton remove=new ImageButton(activity);remove.setImageDrawable(new UiIcon("close",palette.foreground));remove.setBackgroundColor(Color.TRANSPARENT);remove.setContentDescription("移除附件 "+item.name);remove.setPadding(dp(10),dp(10),dp(10),dp(10));card.addView(remove,new LinearLayout.LayoutParams(dp(40),dp(48)));remove.setOnClickListener(v->removeAttachment(item));
        }
        if(strip.getParent() instanceof View)((View)strip.getParent()).setVisibility(count==0?View.GONE:View.VISIBLE);
        changed.run();
    }
    void close(){
        for(Item item:items)if(item.task!=null)item.task.finish("");
        if(computerPicker!=null)computerPicker.dismiss();
        closed=true;if(pickerPopup!=null){pickerPopup.dismiss();pickerPopup=null;}strip=null;for(RemoteApi channel:channels)channel.cancel();worker.shutdownNow();
        String snapshot=manifestSnapshot(items);saveWorker.shutdown();
        try{saveWorker.awaitTermination(1500,TimeUnit.MILLISECONDS);}catch(InterruptedException ignored){}
        writeManifest(snapshot);
    }
}
