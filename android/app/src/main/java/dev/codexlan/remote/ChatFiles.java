package dev.codexlan.remote;

import android.app.*;
import android.content.*;
import android.graphics.*;
import android.net.Uri;
import android.view.*;
import android.widget.*;
import org.json.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;

/** Lazy native previews; file traffic has its own pool and cancellation channel. */
final class ChatFiles {
    private static final int HTML_PREVIEW_LIMIT=8*1024*1024;
    private static final java.util.regex.Pattern UNSAFE_NAME = java.util.regex.Pattern.compile("[^\\p{L}\\p{N}._ -]");
    private final Activity activity;
    private final android.util.LruCache<String, Bitmap> sentThumbnails = new android.util.LruCache<>(48);
    void rememberThumbnail(String uploadId, Bitmap thumbnail) {
        sentThumbnails.put(uploadId, thumbnail);
    }
    private final ExecutorService worker=Executors.newFixedThreadPool(2);
    private final java.util.Set<RemoteApi> channels=ConcurrentHashMap.newKeySet();
    private final class Transfer implements RemoteApi.DownloadProgress {
        volatile RemoteApi channel;
        volatile boolean canceled;
        volatile int retries;
        TransferActions.Task notice;
        boolean running;
        volatile int generation;
        final TransferActions.Retry retry=new TransferActions.Retry();
        final CompletableFuture<File> result=new CompletableFuture<>();
        final RemoteApi original;
        final String chat,job,key;
        final JSONObject ref;
        final File temporary,local;
        final SharedPreferences queue=activity.getSharedPreferences("pending-downloads",Context.MODE_PRIVATE);

        Transfer(RemoteApi api,String chat,JSONObject ref,String key){
            original=api;this.chat=chat;this.ref=ref;this.key=key;job=Digests.sha256(key);
            String filename=job+"-"+previewSuffix(ref.optString("name","file"));
            local=new File(new File(activity.getCacheDir(),"previews"),filename);
            temporary=new File(new File(activity.getFilesDir(),"download-parts"),Digests.sha256(filename)+".part");
            notice=new TransferActions.Task(activity,job,"下载 · "+ref.optString("name"),this::toggle,this::cancel);
            if(ref.optBoolean("paused"))notice.pause(true);
            persist();
        }
        void persist(){
            try{
                JSONObject row=DownloadRecord.source(original.fingerprint,chat,ref).put("paused",notice.paused);
                queue.edit().putString(job,row.toString()).apply();
            }catch(JSONException ignored){}
        }
        void interrupt(){
            retry.clear();
            generation++;
            RemoteApi api=channel;
            if(api!=null)CompletableFuture.runAsync(api::cancel);
        }
        void toggle(){
            if(canceled||result.isDone()||closed)return;
            notice.pause(!notice.paused);
            persist();
            if(notice.paused)interrupt();else start();
        }
        void cancel(){
            if(canceled||result.isDone()||closed)return;
            canceled=true;
            queue.edit().remove(job).apply();
            notice.finish("取消");
            interrupt();
            if(!running)finish(null,new InterruptedIOException());
        }
        // Scheduling and completion run on the main thread. Only active I/O uses a worker.
        void start(){
            if(closed||running||notice.paused||canceled||result.isDone())return;
            retry.clear();
            running=true;
            int attempt=++generation;
            RemoteApi latest=currentApi;
            RemoteApi source=latest!=null&&latest.fingerprint.equals(original.fingerprint)?latest:original;
            worker.execute(()->{
                RemoteApi active=source.readChannel();
                channel=active;channels.add(active);
                try{
                    InteractionPriority.yieldTransfer();
                    if(closed||canceled||notice.paused||attempt!=generation||Thread.currentThread().isInterrupted())throw new InterruptedIOException();
                    File file=download(active);
                    ui(()->complete(attempt,file,null));
                }catch(Exception error){
                    ui(()->complete(attempt,null,error));
                }finally{channels.remove(active);active.cancel();}
            });
        }
        void complete(int attempt,File file,Exception failure){
            running=false;channel=null;
            if(canceled){finish(null,new InterruptedIOException());return;}
            if(file!=null){finish(file,null);return;}
            if(attempt!=generation){start();return;}
            if(ReconnectPolicy.transportFailed(failure) && !(failure instanceof FileNotFoundException)
                && (++retries<=6||failure instanceof java.net.SocketException||failure instanceof java.net.UnknownHostException
                    ||failure instanceof java.net.SocketTimeoutException)){
                notice.show("等待网络恢复 · 重试 "+retries,0,false);
                activity.getWindow().getDecorView().postDelayed(retry.schedule(this::start),Math.min(15000,500L<<Math.min(5,retries)));
                return;
            }
            finish(null,failure);
        }
        void finish(File file,Exception failure){
            loading.remove(key,this);
            queue.edit().remove(job).apply();
            Object source=file!=null&&file.getName().matches("(?i).*\\.html?$")
                ?new JSONArray().put(original.fingerprint).put(chat).put(ref.optString("id")).put(ref.optBoolean("computer")):null;
            if(failure!=null&&!canceled)try{
                JSONObject retry=DownloadRecord.source(original.fingerprint,chat,ref);
                // Keep the 25-entry history small even for very large selections.
                if(retry.toString().length()<=32768)source=retry;
            }catch(JSONException ignored){}
            notice.finish(canceled?"取消":failure==null?"完成":"失败",file,source);
            if(canceled||failure instanceof RemoteApi.ApiException){
                temporary.delete();new File(temporary+".etag").delete();
            }
            if(ref.has("selection")&&(failure==null||canceled||failure instanceof RemoteApi.ApiException))
                worker.execute(()->FolderTransfer.clear(temporary));
            if(failure==null)result.complete(file);else result.completeExceptionally(new CompletionException(failure));
        }
        File download(RemoteApi api)throws Exception{
            File root=local.getParentFile();
            if(!root.isDirectory()&&!root.mkdirs()&&!root.isDirectory())throw new FileNotFoundException("无法建立文件缓存");
            if(local.isFile()&&System.currentTimeMillis()-local.lastModified()<60000)return local;
            temporary.getParentFile().mkdirs();
            if(ref.has("selection")){
                FolderTransfer.fetch(api,chat,ref.getJSONArray("selection"),temporary,
                    ()->closed||canceled||notice.paused,this);
            }else api.downloadTo(temporary,chat,ref.optString("id"),false,this,ref.optBoolean("computer")?"&computer=1":"");
            if(canceled||closed)throw new InterruptedIOException();
            if(!temporary.renameTo(local))throw new FileNotFoundException("保存预览失败");
            trimCache(root,local);
            return local;
        }
        volatile long received;
        volatile long total = -1;

        public void update(long bytes, long expected) {
            total = expected;
            received = bytes;
            notice.progress(bytes,expected,retries);
        }
    }
    private final java.util.Map<String, Transfer> loading = new ConcurrentHashMap<>();
    private volatile boolean closed;
    private String restoredAddress="";
    private volatile RemoteApi currentApi;
    boolean transferring() {
        if (!channels.isEmpty()) return true;
        for (Transfer transfer : loading.values()) if (transfer.running) return true;
        return false;
    }
    void connected(RemoteApi api){
        if(closed)return;
        currentApi=api;
        for(Transfer task:loading.values())task.retry.connected(task.original.fingerprint,api.fingerprint);
    }
    void resumeDownloads(RemoteApi api){
        currentApi=api;
        if(api==null||closed||restoredAddress.equals(api.fingerprint+api.address))return;
        restoredAddress=api.fingerprint+api.address;
        SharedPreferences queue=activity.getSharedPreferences("pending-downloads",Context.MODE_PRIVATE);
        for(var entry:queue.getAll().entrySet()){
            try{
                JSONObject row=new JSONObject((String)entry.getValue());
                if(!api.fingerprint.equals(row.getString("fingerprint")))continue;
                String chat=row.getString("chat");
                if(loading.containsKey(api.fingerprint+":"+chat+":"+row.getString("id")))continue;
                Transfer task=transfer(api,chat,row);
                task.result.whenComplete((file,failure)->ui(()->{
                    if(task.canceled)return;
                    if(failure!=null)error(failure);
                    else Toast.makeText(activity,"下载完成，可在传输任务中打开",Toast.LENGTH_SHORT).show();
                }));
            }catch(Exception invalid){queue.edit().remove(entry.getKey()).apply();}
        }
    }
    ChatFiles(Activity activity){this.activity=activity;}
    private int dp(int value){return Math.round(value*activity.getResources().getDisplayMetrics().density);}
    private TextView label(String value,int size){TextView text=new TextView(activity);text.setText(value);text.setTextSize(size);text.setTextColor(UiPalette.of(activity).foreground);return text;}
    private void ui(Runnable runnable){activity.runOnUiThread(()->{if(!closed&&!activity.isDestroyed())runnable.run();});}
    private void error(Throwable error){ui(()->Toast.makeText(activity,error.getCause()!=null?error.getCause().getMessage():error.getMessage(),Toast.LENGTH_LONG).show());}
    private void showFolder(JSONObject file) {
        String path = file.optString("path");
        new AlertDialog.Builder(activity)
            .setTitle(file.optString("name", "电脑文件夹"))
            .setMessage(path)
            .setPositiveButton("关闭", null)
            .setNeutralButton("复制路径", (dialog, which) -> {
                ClipboardManager clipboard = activity.getSystemService(ClipboardManager.class);
                clipboard.setPrimaryClip(ClipData.newPlainText("电脑文件夹", path));
                if (android.os.Build.VERSION.SDK_INT < 33) Toast.makeText(activity, "路径已复制", Toast.LENGTH_SHORT).show();
            }).show();
    }
    void downloadSelection(RemoteApi api,String chat,java.util.Collection<JSONObject> rows){
        if(rows.size()==1&&!rows.iterator().next().optBoolean("directory")){
            try{openLink(api,chat,new JSONObject(rows.iterator().next().toString()).put("computer",true));}
            catch(Exception e){error(e);}
            return;
        }
        try{
            JSONArray selection=new JSONArray(rows);
            openLink(api,chat,new JSONObject().put("selection",selection).put("name","电脑文件.zip")
                .put("id","zip-"+Digests.sha256(selection.toString())));
        }catch(JSONException invalid){error(invalid);}
    }
    void openLink(RemoteApi api, String chat, JSONObject ref) {
        if ("directory".equals(ref.optString("kind"))) { showFolder(ref); return; }
        Transfer transfer = transfer(api, chat, ref);
        Dialog progress = fileDialog(ref.optString("name"), transfer, null);
        transfer.result.whenComplete((local, failure) -> ui(() -> {
            boolean showPreview = progress.isShowing();
            progress.dismiss();
            if(transfer.canceled)return;
            if (failure != null) new AlertDialog.Builder(activity).setTitle("下载失败")
                .setMessage(failure.getCause()==null?"连接已中断":failure.getCause().getMessage())
                .setPositiveButton("重试",(d,w)->openLink(api,chat,ref)).setNegativeButton("关闭",null).show();
            else if(showPreview&&ref.has("selection"))save(local);
            else if (showPreview) preview(local, ref,api,chat);
            else Toast.makeText(activity, "已缓存，再次点击链接即可打开", Toast.LENGTH_SHORT).show();
        }));
    }

    private Dialog fileDialog(String name, Transfer transfer, File apk) {
        UiKit kit = new UiKit(activity, UiPalette.of(activity));
        Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        ScrollView panel = new ScrollView(activity);
        panel.setBackground(kit.rounded(kit.background, 24));
        panel.setClipToOutline(true);
        LinearLayout card = kit.vertical();
        card.setPadding(dp(22), dp(22), dp(22), dp(20));
        panel.addView(card);
        LinearLayout header = new LinearLayout(activity);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = label(transfer == null ? "安装包已下载" : "正在下载文件", 18);
        title.setTypeface(null, Typeface.BOLD);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        TextView percent = label("", 16);
        percent.setTextColor(kit.accent);
        percent.setTypeface(null, Typeface.BOLD);
        header.addView(percent);
        card.addView(header);
        TextView filename = label(name, 14);
        filename.setTextColor(kit.muted);
        filename.setMaxLines(2);
        filename.setEllipsize(android.text.TextUtils.TruncateAt.END);
        filename.setPadding(0, dp(8), 0, dp(16));
        card.addView(filename);
        if (transfer != null) {
            ProgressBar bar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
            bar.setMax(1000);
            bar.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(kit.accent));
            android.graphics.drawable.ClipDrawable fill = new android.graphics.drawable.ClipDrawable(
                kit.rounded(kit.accent, 5), Gravity.START, android.graphics.drawable.ClipDrawable.HORIZONTAL);
            bar.setProgressDrawable(fill);
            bar.setBackground(kit.rounded(kit.surface(56, 60, 58), 5));
            bar.setClipToOutline(true);
            card.addView(bar, new LinearLayout.LayoutParams(-1, dp(8)));
            TextView size = label("正在获取文件大小…", 13);
            size.setTextColor(kit.muted);
            size.setPadding(0, dp(9), 0, dp(6));
            card.addView(size);
            Button toggle=kit.secondaryButton(transfer.notice.paused?"继续":"暂停");
            Runnable tick = new Runnable() {
                @Override public void run() {
                    if (!dialog.isShowing()) return;
                    long bytes = transfer.received;
                    long total = transfer.total;
                    boolean waiting=transfer.notice.label.startsWith("等待网络");
                    bar.setIndeterminate(total <= 0&&!transfer.notice.paused&&!waiting);
                    title.setText(transfer.notice.paused?"已暂停":waiting?"等待网络恢复":"正在下载文件");
                    toggle.setText(transfer.notice.paused?"继续":"暂停");
                    if (total > 0) {
                        int value = (int) Math.min(1000, bytes * 1000.0 / total);
                        bar.setProgress(value);
                        percent.setText((value / 10) + "%");
                        size.setText(formatSize(bytes) + " / " + formatSize(total)+"\n"+transfer.notice.label);
                    } else if (bytes > 0) {
                        size.setText("已下载 " + formatSize(bytes));
                    } else size.setText(transfer.notice.label);
                    bar.postDelayed(this, 120);
                }
            };
            dialog.setOnShowListener(ignored -> tick.run());
            dialog.setOnDismissListener(ignored -> bar.removeCallbacks(tick));
            Button background = kit.secondaryButton("后台下载");
            background.setOnClickListener(v -> dialog.dismiss());
            card.addView(background);
            toggle.setOnClickListener(v->{transfer.notice.toggle.run();toggle.setText(transfer.notice.paused?"继续":"暂停");});
            card.addView(toggle);
            Button cancel=kit.secondaryButton("取消下载");
            cancel.setOnClickListener(v->{transfer.notice.cancel.run();dialog.dismiss();});
            card.addView(cancel);
        } else {
            Button open = kit.button("打开安装包");
            open.setOnClickListener(v -> { dialog.dismiss(); external(apk); });
            card.addView(open);
            LinearLayout actions = new LinearLayout(activity);
            Button save = kit.secondaryButton("保存到本地");
            save.setOnClickListener(v -> { dialog.dismiss(); save(apk); });
            Button close = kit.secondaryButton("关闭");
            close.setOnClickListener(v -> dialog.dismiss());
            actions.addView(save, new LinearLayout.LayoutParams(0, -2, 1));
            LinearLayout.LayoutParams spacing = new LinearLayout.LayoutParams(0, -2, 1);
            spacing.leftMargin = dp(8);
            actions.addView(close, spacing);
            LinearLayout.LayoutParams actionRow = new LinearLayout.LayoutParams(-1, -2);
            actionRow.topMargin = dp(12);
            card.addView(actions, actionRow);
        }
        dialog.setContentView(panel);
        Window window = dialog.getWindow();
        window.setBackgroundDrawableResource(android.R.color.transparent);
        window.setDimAmount(.36f);
        window.setLayout(Math.min(dp(420), activity.getResources().getDisplayMetrics().widthPixels - dp(40)), -2);
        dialog.show();
        return dialog;
    }

    private String formatSize(long bytes) {
        return android.text.format.Formatter.formatFileSize(activity, bytes);
    }
    void addViewedImage(LinearLayout parent, JSONArray files, String chat, RemoteApi api) {
        JSONObject ref = files == null ? null : files.optJSONObject(0);
        if (api == null || ref == null || !"image".equals(ref.optString("kind"))) return;
        TextView hint = label("正在加载图片…", 12);
        hint.setTextColor(UiPalette.of(activity).muted);
        parent.addView(hint);
        ImageView thumbnail = new ImageView(activity);
        thumbnail.setContentDescription("查看原图：" + ref.optString("name"));
        thumbnail.setAdjustViewBounds(true);
        thumbnail.setScaleType(ImageView.ScaleType.FIT_CENTER);
        thumbnail.setMaxHeight(dp(210));
        thumbnail.setVisibility(View.GONE);
        parent.addView(thumbnail, new LinearLayout.LayoutParams(-1, -2));
        load(api, chat, ref).thenAcceptAsync(file -> {
            try {
                Bitmap bitmap = decode(file, 800);
                if (bitmap == null) throw new IOException("图片无法解码");
                ui(() -> {
                    hint.setVisibility(View.GONE);
                    thumbnail.setImageBitmap(bitmap);
                    thumbnail.setVisibility(View.VISIBLE);
                    thumbnail.setOnClickListener(v -> openLink(api, chat, ref));
                });
            } catch (IOException error) { throw new CompletionException(error); }
        }, worker).exceptionally(error -> {
            ui(() -> {
                hint.setText("图片加载失败 · 点此重试");
                hint.setOnClickListener(v -> openLink(api, chat, ref));
            });
            return null;
        });
    }
    void add(LinearLayout parent,JSONArray files,String chat,RemoteApi api){add(parent,"",files,chat,api,null);}
    void add(LinearLayout parent,String rowKey,JSONArray files,String chat,RemoteApi api,java.util.Map<String,VisualWidgetView> visualCache){
        if(files==null)return;
        for(int i=0;i<files.length();i++){
            JSONObject file=files.optJSONObject(i);if(file==null)continue;
            JSONObject visual=file.optJSONObject("visual");
            if(visual!=null){addVisual(parent,rowKey,file,visual,chat,api,visualCache);continue;}
            if(api==null)continue;
            UiPalette palette=UiPalette.of(activity);
            LinearLayout card=new LinearLayout(activity);card.setOrientation(LinearLayout.VERTICAL);card.setPadding(dp(14),dp(12),dp(14),dp(12));
            android.graphics.drawable.GradientDrawable shape=new android.graphics.drawable.GradientDrawable();shape.setColor(palette.dark?Color.rgb(36,36,36):Color.rgb(244,246,245));shape.setCornerRadius(dp(18));shape.setStroke(dp(1),palette.dark?Color.rgb(55,55,55):Color.rgb(222,227,224));
            card.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(palette.dark?0x22ffffff:0x16000000),shape,null));
            String name=file.optString("name","文件"),kind=file.optString("kind");boolean picture="image".equals(kind);
            boolean folder="directory".equals(kind);
            LinearLayout row=new LinearLayout(activity);row.setGravity(Gravity.CENTER_VERTICAL);card.addView(row);
            ImageView icon=new ImageView(activity);icon.setImageDrawable(new UiIcon(folder?"folder":picture?"image":"file",palette.accent));icon.setPadding(dp(10),dp(10),dp(10),dp(10));android.graphics.drawable.GradientDrawable tile=new android.graphics.drawable.GradientDrawable();tile.setColor(palette.dark?Color.rgb(47,53,49):Color.rgb(229,238,232));tile.setCornerRadius(dp(12));icon.setBackground(tile);row.addView(icon,new LinearLayout.LayoutParams(dp(44),dp(44)));
            Bitmap thumb = sentThumbnails.get(file.optString("uploadId"));
            if (thumb != null) {
                icon.setPadding(0, 0, 0, 0);
                icon.setScaleType(ImageView.ScaleType.CENTER_CROP);
                icon.setClipToOutline(true);
                icon.setImageBitmap(thumb);
            }
            LinearLayout labels=new LinearLayout(activity);labels.setOrientation(LinearLayout.VERTICAL);LinearLayout.LayoutParams labelSpace=new LinearLayout.LayoutParams(0,-2,1);labelSpace.leftMargin=dp(12);labelSpace.rightMargin=dp(10);row.addView(labels,labelSpace);
            String displayName=picture&&name.matches("(?i)codex-clipboard-[a-f0-9-]+\\.(?:png|jpe?g|webp)")?"图片 "+(i+1):name;
            TextView title=label(displayName,14);title.setTypeface(null,Typeface.BOLD);title.setMaxLines(2);title.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);labels.addView(title);
            String extension=name.contains(".")?name.substring(name.lastIndexOf('.')+1).toUpperCase(java.util.Locale.ROOT):"文件";
            String prompt=folder?"电脑文件夹 · 点击查看路径":extension+" · "+(picture?"点击加载图片":"点击查看文件");
            TextView hint=label(prompt,12);hint.setTextColor(palette.muted);hint.setPadding(0,dp(4),0,0);labels.addView(hint);
            ImageView arrow=new ImageView(activity);arrow.setImageDrawable(new UiIcon("next",palette.muted));row.addView(arrow,new LinearLayout.LayoutParams(dp(16),dp(16)));
            if (file.optString("diff").isEmpty()) card.setTag("attachment:" + file.optString("id"));
            card.setContentDescription((folder?"查看文件夹路径：":picture?"加载图片：":"查看文件：")+name);
            if (file.optBoolean("pendingSync")) {
                hint.setText("已发送 · 正在同步");
                arrow.setVisibility(View.GONE);
                card.setContentDescription("已发送：" + name);
                if (thumb != null) card.setOnClickListener(v -> draftImage(name, thumb, null));
            } else if(folder)card.setOnClickListener(v->showFolder(file));
            else card.setOnClickListener(v -> openLink(api, chat, file));
            if(!file.optString("diff").isEmpty()){TextView diff=label("查看变更",13);diff.setTextColor(palette.accent);diff.setGravity(Gravity.CENTER_VERTICAL|Gravity.END);diff.setMinHeight(dp(44));diff.setOnClickListener(v->text(name+" · 变更",file.optString("diff"),null));card.addView(diff);}
            LinearLayout.LayoutParams space=new LinearLayout.LayoutParams(-1,-2);space.topMargin=dp(8);space.bottomMargin=dp(4);parent.addView(card,space);
        }
    }
    private void addVisual(LinearLayout parent,String rowKey,JSONObject file,JSONObject visual,String chat,RemoteApi api,java.util.Map<String,VisualWidgetView> visualCache){
        UiPalette palette=UiPalette.of(activity);
        String title=visual.optString("title").trim();
        if(title.isEmpty()){String labelText=file.optString("label").trim();if(!labelText.isEmpty()&&!labelText.toLowerCase(java.util.Locale.ROOT).matches(".*\\.html?$"))title=labelText;}
        if(title.isEmpty())title="可视化图表";
        String cacheKey=rowKey==null||rowKey.isEmpty()?"":rowKey+":"+file.optString("id");
        VisualWidgetView widget=cacheKey.isEmpty()||visualCache==null?null:visualCache.get(cacheKey);
        if(widget!=null&&widget.isDarkTheme()!=palette.dark){widget.dispose();visualCache.remove(cacheKey);widget=null;}
        if (widget != null && widget.isShown()) widget = null;
        if(widget==null){widget=new VisualWidgetView(activity,true);if(!cacheKey.isEmpty()&&visualCache!=null)visualCache.put(cacheKey,widget);}
        TextView status=label("",12);status.setTextColor(palette.muted);status.setPadding(dp(4),dp(2),dp(4),dp(6));
        final VisualWidgetView targetWidget=widget;
        Runnable reload = new Runnable() {
            private boolean loading;
            @Override public void run() {
                if (loading || closed || activity.isDestroyed() || !targetWidget.isBoundTo(this)) return;
                RemoteApi source = previewSource(api);
                if (source == null) {
                    status.setText("连接电脑后可查看图表");
                    status.setVisibility(View.VISIBLE);
                    return;
                }
                loading = true;
                status.setText("正在加载图表…");
                status.setVisibility(View.VISIBLE);
                status.setOnClickListener(null);
                load(source, chat, file).thenApplyAsync(local -> {
                    try {
                        String html = DocumentContent.text(local, HTML_PREVIEW_LIMIT);
                        if (html.trim().isEmpty()) throw new IOException("图表文件为空");
                        return html;
                    } catch (Exception e) {
                        throw new CompletionException(e);
                    }
                }, worker).whenComplete((html, error) -> ui(() -> {
                    loading = false;
                    if (!targetWidget.isBoundTo(this)) return;
                    if (error != null) {
                        status.setText("图表加载失败 · 点击重试");
                        status.setVisibility(View.VISIBLE);
                        status.setOnClickListener(v -> run());
                        return;
                    }
                    targetWidget.setImageAssets(new HtmlAssets(source, chat, file));
                    targetWidget.setFragment(html);
                    status.setVisibility(View.GONE);
                }));
            }
        };
        View card=VisualWidgetView.wrapInlineCard(activity,title,widget,status,reload);
        if (widget.getFragment().isEmpty()) reload.run();
        else status.setVisibility(View.GONE);
        LinearLayout.LayoutParams space=new LinearLayout.LayoutParams(-1,-2);space.topMargin=dp(8);space.bottomMargin=dp(4);
        parent.addView(card,space);
    }
    private CompletableFuture<File> load(RemoteApi api,String chat,JSONObject ref){
        return transfer(api, chat, ref).result;
    }

    private RemoteApi previewSource(RemoteApi original) {
        RemoteApi latest = currentApi;
        if (latest == null) return original;
        return original == null || latest.fingerprint.equals(original.fingerprint) ? latest : null;
    }

    // Each preview owns its outstanding requests, including when expanded fullscreen.
    final class HtmlAssets {
        private final RemoteApi source;
        private final String chat, id, query;
        private final java.util.Set<RemoteApi> reads = ConcurrentHashMap.newKeySet();
        private volatile boolean ended;

        HtmlAssets(RemoteApi source, String chat, JSONObject file) {
            this(source, chat, file.optString("id"), file.optBoolean("computer") ? "&computer=1&asset=" : "&asset=");
        }

        private HtmlAssets(RemoteApi source, String chat, String id, String query) {
            this.source = source;
            this.chat = chat;
            this.id = id;
            this.query = query;
        }

        HtmlAssets fork() { return new HtmlAssets(source, chat, id, query); }

        android.webkit.WebResourceResponse response(String path) {
            File temp = null;
            try {
                if (ended || source == null || path == null || path.isEmpty()) throw new IOException();
                temp = File.createTempFile("html-asset-", ".tmp", activity.getCacheDir());
                downloadPreview(temp, source, chat, id, query + java.net.URLEncoder.encode(path, "UTF-8"),
                    HTML_PREVIEW_LIMIT, this);
                String ext = path.substring(path.lastIndexOf('.') + 1).toLowerCase(java.util.Locale.ROOT);
                String type = switch (ext) {
                    case "js", "mjs" -> "text/javascript";
                    case "css" -> "text/css";
                    case "svg" -> "image/svg+xml";
                    default -> android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
                };
                java.util.Map<String, String> headers = new java.util.HashMap<>();
                headers.put("Cache-Control", "no-store");
                headers.put("X-Content-Type-Options", "nosniff");
                return new android.webkit.WebResourceResponse(type, "UTF-8", 200, "OK", headers, new FileInputStream(temp));
            } catch (Exception e) {
                return new android.webkit.WebResourceResponse("text/plain", "UTF-8", 404, "Not Found",
                    java.util.Collections.singletonMap("Cache-Control", "no-store"), null);
            } finally {
                if (temp != null) {
                    temp.delete();
                    new File(temp + ".etag").delete();
                }
            }
        }

        void close() {
            ended = true;
            for (RemoteApi channel : reads) CompletableFuture.runAsync(channel::cancel);
        }
    }

    // Inline pictures and adjacent HTML assets can race the gateway's file read limit.
    private void downloadPreview(File temp, RemoteApi original, String chat, String id, String suffix,
                                 long limit, HtmlAssets owner) throws Exception {
        for (int attempt = 0; ; attempt++) {
            InteractionPriority.yieldTransfer();
            RemoteApi source = previewSource(original);
            if (source == null || closed || owner != null && owner.ended || Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
            RemoteApi channel = source.readChannel();
            channels.add(channel);
            if (owner != null) owner.reads.add(channel);
            try {
                if (closed || owner != null && owner.ended) throw new InterruptedIOException();
                channel.downloadTo(temp, chat, id, false, (received, total) -> {
                    if (received > limit || total > limit) throw new IllegalArgumentException("图片超过预览大小");
                }, suffix);
                return;
            } catch (IOException e) {
                if (attempt >= 2 || closed || owner != null && owner.ended || Thread.currentThread().isInterrupted()) throw e;
            } finally {
                channels.remove(channel);
                if (owner != null) owner.reads.remove(channel);
                channel.cancel();
            }
            Thread.sleep(attempt == 0 ? 180 : 500);
        }
    }

    void loadPicture(RemoteApi api, String chat, JSONObject ref, java.util.function.BiConsumer<String, String> ready) {
        String name = ref.optString("name").toLowerCase(java.util.Locale.ROOT);
        if (!name.matches(".+\\.(svg|png|jpe?g|gif|webp|bmp)")) {
            ready.accept(null, null);
            return;
        }
        boolean svg = name.endsWith(".svg");
        long limit = svg ? 1_000_000 : 8_388_608;
        worker.execute(() -> {
            File temp = null;
            try {
                temp = File.createTempFile("picture-", ".tmp", activity.getCacheDir());
                downloadPreview(temp, api, chat, ref.optString("id"), "", limit, null);
                byte[] bytes;
                if (svg) {
                    bytes = java.nio.file.Files.readAllBytes(temp.toPath());
                } else {
                    Bitmap bitmap = decode(temp, 960);
                    if (bitmap == null) throw new IOException("无法解码预览图片");
                    try (ByteArrayOutputStream buffer = new ByteArrayOutputStream()) {
                        if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, buffer)) throw new IOException("无法生成缩略图");
                        bytes = buffer.toByteArray();
                    } finally { bitmap.recycle(); }
                }
                String data = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP);
                ui(() -> ready.accept(svg ? "image/svg+xml" : "image/png", data));
            } catch (Exception ignored) {
                ui(() -> ready.accept(null, null));
            } finally {
                if (temp != null) {
                    temp.delete();
                    new File(temp + ".etag").delete();
                }
            }
        });
    }

    static String previewName(String key,String name){
        return Digests.sha256(key)+"-"+previewSuffix(name);
    }
    private static String previewSuffix(String name){
        if (name.isEmpty()) return "file";
        String safe = UNSAFE_NAME.matcher(name).replaceAll("_");
        // Keep the extension and leave 65 bytes for the digest and separator.
        int start = safe.length(), bytes = 0;
        for (int count = 0; start > 0 && count < 120; count++) {
            int cp = safe.codePointBefore(start);
            bytes += cp < 0x80 ? 1 : cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
            if (bytes > 190) break;
            start -= Character.charCount(cp);
        }
        return safe.substring(start);
    }
    private Transfer transfer(RemoteApi api, String chat, JSONObject ref) {
        String key=api.fingerprint+":"+chat+":"+ref.optString("id");
        Transfer existing=loading.get(key);
        if(existing!=null)return existing;
        Transfer task=new Transfer(api,chat,ref,key);
        loading.put(key,task);
        task.start();
        return task;
    }
    private static void trimCache(File root,File local){
        File[] old=root.listFiles((dir,entry)->!entry.endsWith(".tmp"));
        if(old==null)return;
        java.util.Arrays.sort(old,java.util.Comparator.comparingLong(File::lastModified).reversed());
        long total=0;
        for(int i=0;i<old.length;i++){
            total+=old[i].length();
            if(!old[i].equals(local)&&(i>=48||total>96L*1024*1024))old[i].delete();
        }
    }
    void openCached(File local,JSONArray source){
        if(!local.isFile()){Toast.makeText(activity,"缓存已清理，请重新下载",Toast.LENGTH_SHORT).show();return;}
        if(local.getName().endsWith("-电脑文件.zip"))save(local);
        else try{
            String name=local.getName().replaceFirst("^[a-f0-9]{64}-","");
            String type=mime(local);
            String kind=type!=null&&type.startsWith("image/")?"image":type!=null&&type.startsWith("text/")?"text":"file";
            JSONObject ref=new JSONObject().put("name",name).put("kind",kind);
            RemoteApi api=currentApi;
            if(source!=null&&api!=null&&api.fingerprint.equals(source.optString(0))){
                ref.put("id",source.optString(2)).put("computer",source.optBoolean(3));
                preview(local,ref,api,source.optString(1));
            }else preview(local,ref,null,"");
        }catch(JSONException e){error(e);}
    }
    static Bitmap decode(File file,int edge){BitmapFactory.Options options=new BitmapFactory.Options();options.inJustDecodeBounds=true;BitmapFactory.decodeFile(file.getPath(),options);if(options.outWidth<1||options.outHeight<1)return null;options.inSampleSize=1;while(Math.max(options.outWidth,options.outHeight)/options.inSampleSize>edge)options.inSampleSize*=2;options.inJustDecodeBounds=false;return BitmapFactory.decodeFile(file.getPath(),options);}
    File uploadPreview(File draft,String name){
        return new File(new File(activity.getCacheDir(),"previews"),previewName(draft.getName(),name));
    }
    void retainSentUpload(File draft,String name){
        File local=uploadPreview(draft,name);
        File root=local.getParentFile();
        root.mkdirs();
        // The draft is no longer needed after send. Reuse its storage for recent transfers.
        if(draft.length()<=96L*1024*1024 && draft.renameTo(local)){
            worker.execute(()->trimCache(root,local));
        }else draft.delete();
    }
    void openDraft(File draft,String name){
        worker.execute(()->{
            try{
                File local=uploadPreview(draft,name);
                if(!local.isFile()){
                    local.getParentFile().mkdirs();
                    File temp=File.createTempFile("preview-",".tmp",local.getParentFile());
                    try{
                        java.nio.file.Files.copy(draft.toPath(),temp.toPath(),java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                        if(!temp.renameTo(local))throw new IOException("保存预览失败");
                    }finally{temp.delete();}
                    trimCache(local.getParentFile(),local);
                }
                ui(()->openCached(local,null));
            }catch(Exception error){error(error);}
        });
    }
    private void preview(File local,JSONObject ref,RemoteApi api,String chat){
        String kind=ref.optString("kind"),name=ref.optString("name");
        String lower=name.toLowerCase(java.util.Locale.ROOT);
        String extension=lower.contains(".")?lower.substring(lower.lastIndexOf('.')+1):"";
        if (extension.equals("apk")) {
            fileDialog(name, null, local);
            return;
        }
        if(java.util.Arrays.asList("xlsx","pptx","odt","ods","odp","rtf","csv","tsv","zip").contains(extension)){worker.execute(()->{try{String html=OfficeContent.preview(local,extension);ui(()->office(local,html));}catch(Exception e){ui(()->document(local,"此文件暂时无法预览，可从左上角菜单选择其他应用打开。",false));}});return;}
        if(lower.endsWith(".docx")||lower.endsWith(".doc")){worker.execute(()->{try{String value=WordContent.preview(local);ui(()->office(local,value));}catch(Exception e){ui(()->document(local,"此 Word 文档暂时无法预览，可从左上角菜单选择其他应用打开。",false));}});return;}
        if(lower.endsWith(".md")||lower.endsWith(".markdown")||lower.endsWith(".svg")||lower.endsWith(".mmd")||lower.endsWith(".mermaid")){worker.execute(()->{try{String value=DocumentContent.text(local);String rendered=lower.endsWith(".svg")?"```svg\n"+value+"\n```":lower.endsWith(".mmd")||lower.endsWith(".mermaid")?"```mermaid\n"+value+"\n```":value;ui(()->markdown(local,rendered));}catch(Exception e){error(e);}});return;}
        if("image".equals(kind)){worker.execute(()->{try{Bitmap bitmap=decode(local,2400);if(bitmap==null)throw new IOException("图片格式暂不支持");ui(()->imagePreview(local,bitmap,null,null));}catch(Exception e){error(e);}});}
        else if(extension.equals("html")||extension.equals("htm"))worker.execute(()->{try{String source=DocumentContent.text(local,HTML_PREVIEW_LIMIT);ui(()->html(local,source,api,chat,ref));}catch(Exception e){ui(()->document(local,"HTML 文件过大或无法预览，可从左上角菜单选择其他应用打开。",false));}});
        else if("text".equals(kind))worker.execute(()->{try{String value=DocumentContent.text(local);ui(()->document(local,value,false));}catch(Exception e){ui(()->document(local,"文件内容过大，可从左上角菜单保存或使用其他应用打开。",false));}});
        else if(name.toLowerCase(java.util.Locale.ROOT).endsWith(".pdf"))pdf(local,name);
        else document(local,"文件已读取，可从左上角菜单保存到本地或使用其他应用打开。",false);
    }
    void draftImage(String title, Bitmap bitmap, Runnable remove) {
        imagePreview(null, bitmap, title, remove);
    }
    private void imagePreview(File local, Bitmap bitmap, String title, Runnable remove) {
        android.util.DisplayMetrics screen = activity.getResources().getDisplayMetrics();
        int width = imageWidth(screen.widthPixels, screen.heightPixels);
        int height = Math.min(Math.round(screen.heightPixels * .88f),
            Math.max(dp(100), Math.round(width * (bitmap.getHeight() / (float) bitmap.getWidth()))));
        ZoomImage image = new ZoomImage(activity, bitmap);
        image.setMinimumHeight(0);
        image.setContentDescription("图片，双指缩放，双击放大");
        previewCard(local, image, width, height, null, title, remove);
    }
    static int imageWidth(int width, int height) {
        return Math.round(width * (width > height ? .86f : .94f));
    }
    private int previewWidth(){return Math.min(dp(420),activity.getResources().getDisplayMetrics().widthPixels-dp(32));}
    private void previewCard(File local,View content,int width,int height){
        previewCard(local,content,width,height,null);
    }
    private void previewCard(File local,View content,int width,int height,Runnable cleanup){
        previewCard(local, content, width, height, cleanup, null, null);
    }
    private void previewCard(File local, View content, int width, int height, Runnable cleanup, String title, Runnable remove) {
        UiKit ui = new UiKit(activity, UiPalette.of(activity));
        Dialog dialog = ui.fullscreenDialog();
        Window window = dialog.getWindow();
        if (window == null) return;
        window.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        FrameLayout shade = new FrameLayout(activity);
        shade.setBackgroundColor(0x73000000);
        shade.setOnClickListener(v -> dialog.dismiss());
        FrameLayout card = new FrameLayout(activity);
        android.graphics.drawable.GradientDrawable background = ui.rounded(ui.surface(35, 35, 35), 24);
        card.setBackground(background);
        card.setClipToOutline(true);
        card.setClickable(true);
        card.addView(content, new FrameLayout.LayoutParams(-1, -1));
        shade.addView(card, new FrameLayout.LayoutParams(width, height, Gravity.CENTER));
        ImageButton close = overlay("close", "关闭预览");
        ImageButton more = overlay("more", "预览选项");
        for (ImageButton button : new ImageButton[]{close, more}) {
            int side = button == more ? Gravity.START : Gravity.END;
            FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(dp(36), dp(36), Gravity.TOP | side);
            params.setMargins(dp(8), dp(8), dp(8), dp(8));
            card.addView(button, params);
        }
        close.setOnClickListener(v -> dialog.dismiss());
        int originalFlags = window.getDecorView().getSystemUiVisibility();
        Runnable toggle = () -> {
            boolean full = !card.isSelected();
            card.setSelected(full);
            background.setCornerRadius(full ? 0 : dp(24));
            card.setLayoutParams(new FrameLayout.LayoutParams(full ? -1 : width, full ? -1 : height, Gravity.CENTER));
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                window.setDecorFitsSystemWindows(!full);
                WindowInsetsController controller = window.getInsetsController();
                if (controller != null && full) {
                    controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                    controller.hide(WindowInsets.Type.systemBars());
                } else if (controller != null) controller.show(WindowInsets.Type.systemBars());
            } else {
                window.getDecorView().setSystemUiVisibility(full ? View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION : originalFlags);
            }
        };
        more.setOnClickListener(v -> previewMenu(local, more, dialog, card.isSelected(), toggle, title, remove));
        if (cleanup != null) dialog.setOnDismissListener(d -> cleanup.run());
        dialog.setContentView(shade);
        dialog.show();
    }
    private ImageButton overlay(String icon,String description){ImageButton button=new ImageButton(activity);button.setImageDrawable(new UiIcon(icon,Color.WHITE));button.setPadding(dp(9),dp(9),dp(9),dp(9));android.graphics.drawable.GradientDrawable background=new android.graphics.drawable.GradientDrawable();background.setColor(0x99000000);background.setShape(android.graphics.drawable.GradientDrawable.OVAL);button.setBackground(background);button.setContentDescription(description);return button;}
    private void text(String name,String value,File local){TextView content=label(value,13);content.setTypeface(Typeface.MONOSPACE);content.setTextIsSelectable(true);content.setPadding(dp(16),dp(12),dp(16),dp(12));HorizontalScrollView horizontal=new HorizontalScrollView(activity);horizontal.addView(content);ScrollView scroll=new ScrollView(activity);scroll.addView(horizontal);AlertDialog.Builder dialog=new AlertDialog.Builder(activity).setTitle(name).setView(scroll).setPositiveButton("关闭",null);if(local!=null)dialog.setNeutralButton("其他应用打开",(d,w)->external(local));dialog.show();}
    private void document(File local,String value,boolean rich){
        UiPalette palette=UiPalette.of(activity);TextView content=label("",15);content.setLineSpacing(dp(4),1.12f);content.setTextIsSelectable(true);content.setPadding(dp(20),dp(56),dp(20),dp(24));
        content.setText(rich?DocumentStyle.render(value,palette.accent,palette.muted):value);
        ScrollView scroll=new ScrollView(activity);scroll.setFillViewport(true);scroll.addView(content,new ScrollView.LayoutParams(-1,-2));previewCard(local,scroll,previewWidth(),(int)(activity.getResources().getDisplayMetrics().heightPixels*.72f));
    }
    private void markdown(File local,String source){
        RichMessageView web=new RichMessageView(activity,source,false);
        previewCard(local,web,previewWidth(),(int)(activity.getResources().getDisplayMetrics().heightPixels*.72f),web::dispose);
    }
    void saveGenerated(String name,String base64){worker.execute(()->{try{byte[] bytes=android.util.Base64.decode(base64,android.util.Base64.DEFAULT);if(bytes.length>12*1024*1024)throw new IOException("图形文件过大");File root=new File(activity.getCacheDir(),"previews");root.mkdirs();File target=new File(root,java.util.UUID.randomUUID()+"-"+name);try(FileOutputStream output=new FileOutputStream(target)){output.write(bytes);}ui(()->save(target));}catch(Exception error){error(error);}});}
    File writeExport(String name,String content) throws IOException {
        String safe=name.replaceAll("[^\\p{L}\\p{N}._ -]","_").trim();
        if(safe.isEmpty())safe="codex-chat.md";
        if(safe.length()>120)safe=safe.substring(safe.length()-120);
        File root=new File(activity.getCacheDir(),"previews");
        if(!root.isDirectory()&&!root.mkdirs())throw new IOException("无法建立导出缓存");
        File target=new File(root,Digests.sha256(java.util.UUID.randomUUID().toString())+"-"+safe);
        try(FileOutputStream output=new FileOutputStream(target)){output.write(content.getBytes(StandardCharsets.UTF_8));}
        return target;
    }
    void saveFile(File local){save(local);}
    void shareFile(File local,String title){
        Uri uri=new Uri.Builder().scheme("content").authority(activity.getPackageName()+".previews").appendPath(local.getName()).build();
        String type=mime(local);
        if("application/octet-stream".equals(type)&&local.getName().toLowerCase(java.util.Locale.ROOT).endsWith(".md"))type="text/markdown";
        Intent intent=new Intent(Intent.ACTION_SEND).setType(type).putExtra(Intent.EXTRA_STREAM,uri).putExtra(Intent.EXTRA_SUBJECT,title).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        intent.setClipData(ClipData.newRawUri(title,uri));
        try{activity.startActivity(Intent.createChooser(intent,title));}catch(ActivityNotFoundException e){Toast.makeText(activity,"手机未找到可分享的应用",Toast.LENGTH_LONG).show();}
    }
    void remoteImage(String address){
        Toast.makeText(activity,"正在加载图片…",Toast.LENGTH_SHORT).show();
        worker.execute(()->{try{
            java.net.URL url=new java.net.URL(address);byte[] bytes=null;String mime="";
            for(int redirect=0;redirect<4;redirect++){
                if(!"https".equals(url.getProtocol())||url.getUserInfo()!=null)throw new IOException("图片链接需使用无凭据的 HTTPS 地址");
                javax.net.ssl.HttpsURLConnection connection=(javax.net.ssl.HttpsURLConnection)url.openConnection();connection.setInstanceFollowRedirects(false);connection.setConnectTimeout(8000);connection.setReadTimeout(15000);
                try{
                    int status=connection.getResponseCode();if(status>=300&&status<400){String next=connection.getHeaderField("Location");if(next==null)throw new IOException("图片跳转地址无效");url=new java.net.URL(url,next);continue;}
                    if(status!=200)throw new IOException("图片加载失败（"+status+"）");mime=connection.getContentType();if(mime==null||!mime.toLowerCase(java.util.Locale.ROOT).startsWith("image/"))throw new IOException("链接未返回图片");if(connection.getContentLengthLong()>12*1024*1024)throw new IOException("图片超过 12 MB");
                    ByteArrayOutputStream output=new ByteArrayOutputStream();
                    try(InputStream input=connection.getInputStream()){
                        byte[] buffer=new byte[32768];int count;
                        while((count=input.read(buffer))!=-1){
                            InteractionPriority.yieldTransfer();
                            if(closed||Thread.currentThread().isInterrupted())throw new InterruptedIOException();
                            if(output.size()+count>12*1024*1024)throw new IOException("图片超过 12 MB");
                            output.write(buffer,0,count);
                        }
                    }
                    bytes=output.toByteArray();break;
                }finally{connection.disconnect();}
            }
            if(bytes==null)throw new IOException("图片链接跳转次数过多");boolean svg=mime.toLowerCase(java.util.Locale.ROOT).contains("svg");String extension=svg?"svg":mime.contains("png")?"png":mime.contains("webp")?"webp":mime.contains("gif")?"gif":"jpg";
            File root=new File(activity.getCacheDir(),"previews");root.mkdirs();File target=new File(root,java.util.UUID.randomUUID()+"-image."+extension);try(FileOutputStream output=new FileOutputStream(target)){output.write(bytes);}
            if(svg){String source=new String(bytes,StandardCharsets.UTF_8);ui(()->markdown(target,"```svg\n"+source+"\n```"));}
            else{Bitmap bitmap=decode(target,2400);if(bitmap==null)throw new IOException("图片格式暂不支持");ui(()->imagePreview(target,bitmap,null,null));}
        }catch(Exception error){error(error);}});
    }
    private void office(File local,String body){
        UiPalette p=UiPalette.of(activity);android.webkit.WebView web=new android.webkit.WebView(activity);
        android.webkit.WebSettings settings=web.getSettings();settings.setJavaScriptEnabled(false);settings.setAllowFileAccess(false);settings.setAllowContentAccess(false);settings.setBlockNetworkLoads(true);settings.setBlockNetworkImage(true);settings.setDomStorageEnabled(false);settings.setCacheMode(android.webkit.WebSettings.LOAD_NO_CACHE);settings.setMixedContentMode(android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW);settings.setBuiltInZoomControls(true);settings.setDisplayZoomControls(false);
        web.setWebViewClient(new android.webkit.WebViewClient(){@Override public boolean shouldOverrideUrlLoading(android.webkit.WebView view,android.webkit.WebResourceRequest request){return true;}@Override public android.webkit.WebResourceResponse shouldInterceptRequest(android.webkit.WebView view,android.webkit.WebResourceRequest request){return new android.webkit.WebResourceResponse("text/plain","UTF-8",new ByteArrayInputStream(new byte[0]));}});
        String foreground=p.dark?"#eeeeee":"#202521",background=p.dark?"#232323":"#fafbfa",border=p.dark?"#4b514d":"#d9e0db";
        web.setBackgroundColor(p.dark?Color.rgb(35,35,35):Color.rgb(250,251,250));
        String html="<!doctype html><html><head><meta name='viewport' content='width=device-width, initial-scale=1'><meta http-equiv='Content-Security-Policy' content=\"default-src 'none'; style-src 'unsafe-inline'\"><style>"
            +"*{box-sizing:border-box}body{margin:0;padding:56px 18px 28px;background:"+background+";color:"+foreground+";font:16px sans-serif;line-height:1.8;overflow-wrap:break-word}"
            +"h1,h2,h3,h4,h5,h6{line-height:1.45;margin:1.1em 0 .55em;font-weight:650}h1{font-size:25px}h2{font-size:22px}h3{font-size:19px}h4,h5,h6{font-size:17px}p{margin:.45em 0;white-space:pre-wrap}"
            +".wide{overflow-x:auto;width:100%;margin:14px 0 18px;padding-bottom:6px;overscroll-behavior-x:contain}table{border-collapse:collapse;font-size:14px;min-width:100%;width:max-content;line-height:1.65}td,th{border:1px solid "+border+";padding:10px 12px;min-width:96px;max-width:280px;vertical-align:top;white-space:normal;overflow-wrap:anywhere}th{font-weight:650;background:"+(p.dark?"#343a36":"#e6eee8")+"}.word-table td{min-width:100px;max-width:300px}.word-table p{margin:0 0 .35em;text-indent:0!important}"
            +"pre{overflow-x:auto;padding:14px;border-radius:12px;background:"+(p.dark?"#191d1a":"#eef2ef")+";white-space:pre;font:13px/1.65 monospace}code{font-family:monospace}p code,td code,th code{padding:2px 4px;border-radius:4px;background:"+(p.dark?"#353b36":"#e9efeb")+"}pre code{padding:0;background:none}blockquote{margin:10px 0;border-left:3px solid "+border+";padding:4px 12px;color:"+(p.dark?"#b6bfb8":"#606b63")+"}.gap{height:6px}.list{padding-left:10px}.link{color:"+(p.dark?"#a8d4b6":"#245840")+"}.fraction{display:inline-flex;vertical-align:middle;flex-direction:column;text-align:center;line-height:1.3;padding:0 3px}.fraction>span:first-child{border-bottom:1px solid currentColor}.prose{white-space:pre-wrap;font:inherit}section{border:1px solid "+border+";border-radius:16px;padding:14px;margin:12px 0}caption{font-size:12px;caption-side:bottom;padding:10px}sup,sub{font-size:75%}</style></head><body>"+body+"</body></html>";
        web.loadDataWithBaseURL(null,html,"text/html","UTF-8",null);
        previewCard(local,web,previewWidth(),(int)(activity.getResources().getDisplayMetrics().heightPixels*.72f),()->{
            web.stopLoading();
            if(web.getParent() instanceof ViewGroup parent)parent.removeView(web);
            web.destroy();
        });
    }
    private void html(File local,String source,RemoteApi api,String chat,JSONObject ref){
        UiPalette palette=UiPalette.of(activity);
        android.webkit.WebView web=new android.webkit.WebView(activity);
        android.webkit.WebSettings settings=web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setBlockNetworkLoads(false);
        settings.setBlockNetworkImage(false);
        settings.setCacheMode(android.webkit.WebSettings.LOAD_NO_CACHE);
        settings.setMixedContentMode(android.webkit.WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        settings.setBuiltInZoomControls(true);
        settings.setDisplayZoomControls(false);
        settings.setSupportZoom(true);
        web.setBackgroundColor(palette.dark?Color.rgb(35,35,35):Color.rgb(250,251,250));
        String host="preview-"+Digests.sha256(local.getName()).substring(0,24)+".invalid";
        HtmlAssets assets = new HtmlAssets(api, chat, ref);
        web.setWebViewClient(new android.webkit.WebViewClient(){
            @Override public android.webkit.WebResourceResponse shouldInterceptRequest(android.webkit.WebView view,android.webkit.WebResourceRequest request){
                Uri uri=request.getUrl();
                if(!host.equals(uri.getHost()))return null;
                String path = uri.getPath();
                return assets.response(path == null || !path.startsWith("/") ? null : path.substring(1));
            }
            @Override public boolean shouldOverrideUrlLoading(android.webkit.WebView view,android.webkit.WebResourceRequest request){
                if(request==null||!request.isForMainFrame())return false;
                String scheme=request.getUrl().getScheme();
                if(host.equals(request.getUrl().getHost()))return false;
                if("http".equalsIgnoreCase(scheme)||"https".equalsIgnoreCase(scheme)||"mailto".equalsIgnoreCase(scheme)){
                    try{activity.startActivity(new Intent(Intent.ACTION_VIEW,request.getUrl()));}catch(ActivityNotFoundException ignored){}
                    return true;
                }
                return false;
            }
            @Override public boolean shouldOverrideUrlLoading(android.webkit.WebView view,String url){
                try{activity.startActivity(new Intent(Intent.ACTION_VIEW,Uri.parse(url)));}catch(ActivityNotFoundException ignored){}
                return true;
            }
        });
        String base="https://"+host+"/";
        web.loadDataWithBaseURL(base,source,"text/html","UTF-8",null);
        previewCard(local,web,previewWidth(),(int)(activity.getResources().getDisplayMetrics().heightPixels*.72f),()->{
            assets.close();
            web.stopLoading();
            if(web.getParent() instanceof ViewGroup parent)parent.removeView(web);
            web.destroy();
        });
    }
    private void pdf(File local,String name){
        int width=previewWidth(),height=(int)(activity.getResources().getDisplayMetrics().heightPixels*.72f);
        FrameLayout body=new FrameLayout(activity);TextView status=label("正在加载…",13);status.setGravity(Gravity.CENTER);
        PdfPages pages=new PdfPages(activity,local,width,status);body.addView(new PdfZoom(activity,pages),new FrameLayout.LayoutParams(-1,-1));body.addView(status,new FrameLayout.LayoutParams(-1,-1));previewCard(local,body,width,height);
    }
    private void previewMenu(File local, View anchor, Dialog dialog, boolean fullscreen, Runnable toggle, String title, Runnable remove) {
        UiKit ui = new UiKit(activity, UiPalette.of(activity));
        LinearLayout panel = ui.vertical();
        panel.setPadding(dp(6), dp(6), dp(6), dp(6));
        panel.setBackground(ui.rounded(ui.surface(43, 43, 43), 18));
        panel.setClipToOutline(true);
        PopupWindow[] popup = new PopupWindow[1];
        if (title != null) {
            TextView info = ui.text(title, 12, ui.muted);
            info.setPadding(dp(12), dp(6), dp(12), dp(6));
            panel.addView(info);
        }
        class Menu {
            void add(String text, String symbol, Runnable action) {
                LinearLayout row = new LinearLayout(activity);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(12), 0, dp(12), 0);
                ImageView icon = new ImageView(activity);
                icon.setImageDrawable(new UiIcon(symbol, ui.accent));
                row.addView(icon, new LinearLayout.LayoutParams(dp(20), dp(20)));
                TextView label = label(text, 14);
                label.setGravity(Gravity.CENTER_VERTICAL);
                label.setPadding(dp(12), 0, 0, 0);
                row.addView(label, new LinearLayout.LayoutParams(0, dp(46), 1));
                row.setContentDescription(text);
                row.setOnClickListener(v -> { popup[0].dismiss(); action.run(); });
                panel.addView(row);
            }
        }
        Menu menu = new Menu();
        menu.add(fullscreen ? "退出全屏" : "全屏查看", "expand", toggle);
        if (remove != null) menu.add("移除附件", "close", () -> { dialog.dismiss(); remove.run(); });
        if (local != null) {
            menu.add("保存到本地", "download", () -> save(local));
            menu.add("其他应用打开", "file", () -> external(local));
        }
        popup[0] = AnchoredMenu.below(activity, anchor, panel, dp(220));
    }
    private void save(File local){
        activity.getSharedPreferences("previewExport",Context.MODE_PRIVATE).edit().putString("file",local.getName()).apply();
        Intent intent=new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(mime(local)).putExtra(Intent.EXTRA_TITLE,local.getName().replaceFirst("^[a-f0-9]{64}-",""));
        try{activity.startActivityForResult(intent,208);}catch(ActivityNotFoundException e){Toast.makeText(activity,"手机未提供文件保存界面",Toast.LENGTH_LONG).show();}
    }
    boolean saveResult(int request,int result,Intent data){
        if(request!=208)return false;String name=activity.getSharedPreferences("previewExport",Context.MODE_PRIVATE).getString("file","");activity.getSharedPreferences("previewExport",Context.MODE_PRIVATE).edit().remove("file").apply();
        if(result!=Activity.RESULT_OK||data==null||data.getData()==null)return true;Uri target=data.getData();
        worker.execute(()->{try{File root=new File(activity.getCacheDir(),"previews"),source=new File(root,name);if(!source.getCanonicalFile().getParentFile().equals(root.getCanonicalFile())||!source.isFile())throw new IOException("缓存已移除，请重新打开文件后保存");try(InputStream input=new FileInputStream(source);OutputStream output=activity.getContentResolver().openOutputStream(target,"w")){if(output==null)throw new IOException("无法写入所选位置");byte[] bytes=new byte[16384];int n;while((n=input.read(bytes))!=-1)output.write(bytes,0,n);}ui(()->saved(target));}catch(Exception e){error(e);}});return true;
    }
    private void saved(Uri target){
        new AlertDialog.Builder(activity).setTitle("文件已保存").setPositiveButton("完成",null)
            .setNeutralButton("打开所在文件夹",(d,w)->{
                try{
                    String id=android.provider.DocumentsContract.getDocumentId(target);
                    int slash=id.lastIndexOf('/');
                    if(slash<0)throw new IllegalArgumentException();
                    Uri folder=android.provider.DocumentsContract.buildDocumentUri(target.getAuthority(),id.substring(0,slash));
                    activity.startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(folder,"vnd.android.document/directory")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
                }catch(Exception unavailable){
                    try{activity.startActivity(new Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS));}
                    catch(ActivityNotFoundException e){Toast.makeText(activity,"请在文件管理器中查看",Toast.LENGTH_SHORT).show();}
                }
            }).show();
    }
    private String mime(File local){Uri uri=new Uri.Builder().scheme("content").authority(activity.getPackageName()+".previews").appendPath(local.getName()).build();return activity.getContentResolver().getType(uri);}
    private void external(File local){Uri uri=new Uri.Builder().scheme("content").authority(activity.getPackageName()+".previews").appendPath(local.getName()).build();String mime=activity.getContentResolver().getType(uri);Intent intent=new Intent(Intent.ACTION_VIEW).setDataAndType(uri,mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);intent.setClipData(ClipData.newRawUri("文件",uri));try{activity.startActivity(Intent.createChooser(intent,"打开文件"));}catch(ActivityNotFoundException e){Toast.makeText(activity,"手机尚未安装支持此格式的查看器",Toast.LENGTH_LONG).show();}}
    void close(){closed=true;for(Transfer task:loading.values())task.notice.finish("");for(RemoteApi channel:channels)channel.cancel();worker.shutdownNow();}
    static final class ZoomImage extends View {
        final Bitmap bitmap;final Paint paint=new Paint(3);final ScaleGestureDetector pinch;final GestureDetector gestures;float zoom=1,x,y,lastX,lastY;
        ZoomImage(Activity context,Bitmap bitmap){super(context);this.bitmap=bitmap;setMinimumHeight(Math.round(380*getResources().getDisplayMetrics().density));pinch=new ScaleGestureDetector(context,new ScaleGestureDetector.SimpleOnScaleGestureListener(){public boolean onScale(ScaleGestureDetector detector){zoom=Math.max(1,Math.min(6,zoom*detector.getScaleFactor()));if(zoom==1)x=y=0;invalidate();return true;}});gestures=new GestureDetector(context,new GestureDetector.SimpleOnGestureListener(){public boolean onDown(MotionEvent e){return true;}public boolean onDoubleTap(MotionEvent e){zoom=zoom>1?1:2.5f;x=y=0;invalidate();return true;}});}
        protected void onDraw(Canvas canvas){float fit=Math.min(getWidth()/(float)bitmap.getWidth(),getHeight()/(float)bitmap.getHeight());canvas.save();canvas.translate(getWidth()/2f+x,getHeight()/2f+y);canvas.scale(fit*zoom,fit*zoom);canvas.drawBitmap(bitmap,-bitmap.getWidth()/2f,-bitmap.getHeight()/2f,paint);canvas.restore();}
        public boolean onTouchEvent(MotionEvent e){pinch.onTouchEvent(e);gestures.onTouchEvent(e);if(e.getActionMasked()==MotionEvent.ACTION_DOWN){lastX=e.getX();lastY=e.getY();}else if(e.getActionMasked()==MotionEvent.ACTION_MOVE){if(!pinch.isInProgress()&&zoom>1){x+=e.getX()-lastX;y+=e.getY()-lastY;invalidate();}lastX=e.getX();lastY=e.getY();}return true;}
    }
}
