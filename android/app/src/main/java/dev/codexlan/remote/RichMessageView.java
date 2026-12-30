package dev.codexlan.remote;

import android.annotation.SuppressLint;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;
import java.io.ByteArrayInputStream;
import java.util.Collections;
import java.util.Set;
import org.json.JSONObject;

/** Offline, sandboxed message renderer. Markdown never supplies executable code. */
final class RichMessageView extends PreviewWebView {
    @Override public android.view.ActionMode startActionMode(android.view.ActionMode.Callback callback, int type) {
        android.view.ActionMode mode = super.startActionMode(callback, type);
        if (mode != null && getContext() instanceof MainActivity activity) {
            java.util.function.Consumer<String> recipient = activity.quoteTarget();
            android.view.MenuItem quote = mode.getMenu().add(0, 0, 0, "引用");
            quote.setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS);
            quote.setOnMenuItemClickListener(item -> {
                evaluateJavascript("window.getSelection().toString()", value -> {
                    mode.finish();
                    try {
                        Object selected = new org.json.JSONTokener(value).nextValue();
                        if (selected instanceof String text) recipient.accept(text);
                    } catch (org.json.JSONException ignored) {}
                });
                return true;
            });
            mode.invalidate();
        }
        return mode;
    }
    private static final String ORIGIN="https://appassets.androidplatform.net";
    private static final String PREFIX="/assets/renderer/";
    private static final int MAX_HEIGHT_CACHE=256;
    private String source="";
    private String chatId="";
    private org.json.JSONArray linkFiles;
    private boolean loaded,dark,streaming;
    private boolean fullscreenVisual;
    private boolean restoreFirstRender;
    void restoreFirstRender() { restoreFirstRender = true; }
    private final RichRenderQueue renderQueue = new RichRenderQueue();
    private final Runnable renderFrame = () -> {
        if (renderQueue.onFrame()) renderLatest();
    };
    private static boolean heightsLoaded;
    private static android.content.SharedPreferences heightPrefs;
    private static final java.util.Map<String,Integer> heights=new java.util.LinkedHashMap<String,Integer>(MAX_HEIGHT_CACHE,.75f,true){
        @Override protected boolean removeEldestEntry(java.util.Map.Entry<String,Integer> entry){
            boolean evict=size()>MAX_HEIGHT_CACHE;
            if(evict&&heightPrefs!=null)pendingRemovals.add(entry.getKey());
            return evict;
        }
    };
    private static final java.util.Map<String,Integer> pendingSaves=new java.util.HashMap<>();
    private static final java.util.Set<String> pendingRemovals=new java.util.HashSet<>();
    private static android.os.Handler cacheHandler;
    private static final Runnable flushHeights=()->{
        if(heightPrefs==null||(pendingSaves.isEmpty()&&pendingRemovals.isEmpty()))return;
        android.content.SharedPreferences.Editor editor=heightPrefs.edit();
        for(String key:pendingRemovals)editor.remove(key);
        for(java.util.Map.Entry<String,Integer> entry:pendingSaves.entrySet())editor.putInt(entry.getKey(),entry.getValue());
        pendingRemovals.clear();pendingSaves.clear();editor.apply();
    };
    private static void ensureCache(Context context){
        if(heightsLoaded)return;
        heightsLoaded=true;
        heightPrefs=context.getApplicationContext().getSharedPreferences("rich_heights",Context.MODE_PRIVATE);
        for(java.util.Map.Entry<String,?> entry:heightPrefs.getAll().entrySet()){
            if(entry.getValue() instanceof Integer)heights.put(entry.getKey(),(Integer)entry.getValue());
        }
    }
    private static void recordHeight(String key,int height){
        Integer prev=heights.put(key,height);
        if(prev!=null&&prev==height)return;
        pendingRemovals.remove(key);
        pendingSaves.put(key,height);
        if(cacheHandler==null)cacheHandler=new android.os.Handler(android.os.Looper.getMainLooper());
        cacheHandler.removeCallbacks(flushHeights);
        cacheHandler.postDelayed(flushHeights,800);
    }
    private String heightKey(String markdown,String hash){
        return getResources().getDisplayMetrics().widthPixels+":"+dark+":"+markdown.length()+":"
            +(hash==null?MessageBody.fnv1a64Hex(markdown):hash);
    }
    private int initialHeight(String markdown,String hash){
        ensureCache(getContext());
        Integer cached=heights.get(heightKey(markdown,hash));if(cached!=null)return cached;
        float density=getResources().getDisplayMetrics().density;
        return dp(MessageBody.estimateHeightDp(markdown,Math.round(getResources().getDisplayMetrics().widthPixels/density)));
    }
    private final boolean fitContent;
    private int revision;
    private int fileScope;
    private Runnable messageTap;

    RichMessageView(Context context,String markdown) {
        this(context,markdown,true);
    }
    RichMessageView(Context context,String markdown,boolean fitContent) {
        this(context,markdown,fitContent,null);
    }
    @SuppressLint({"SetJavaScriptEnabled","JavascriptInterface"})
    RichMessageView(Context context,String markdown,boolean fitContent,String initialHash) {
        super(context);this.fitContent=fitContent;dark=UiPalette.of(context).dark;
        setBackgroundColor(Color.TRANSPARENT);setVerticalScrollBarEnabled(!fitContent);setHorizontalScrollBarEnabled(false);
        setOverScrollMode(fitContent?OVER_SCROLL_NEVER:OVER_SCROLL_IF_CONTENT_SCROLLS);setFocusable(true);
        WebSettings settings=getSettings();settings.setJavaScriptEnabled(true);
        settings.setAllowFileAccess(false);settings.setAllowContentAccess(false);
        settings.setAllowFileAccessFromFileURLs(false);settings.setAllowUniversalAccessFromFileURLs(false);
        settings.setDomStorageEnabled(false);settings.setDatabaseEnabled(false);
        settings.setGeolocationEnabled(false);settings.setBlockNetworkLoads(true);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setSupportMultipleWindows(false);settings.setJavaScriptCanOpenWindowsAutomatically(false);
        if(!fitContent){settings.setBuiltInZoomControls(true);settings.setDisplayZoomControls(false);settings.setSupportZoom(true);}
        settings.setTextZoom(100);settings.setDefaultTextEncodingName("UTF-8");
        addJavascriptInterface(new NativeCallbacks(),"CodexNative");
        setWebViewClient(new WebViewClient(){
            @Override public WebResourceResponse shouldInterceptRequest(WebView view,WebResourceRequest request){
                Uri uri=request.getUrl();String relative=uri.getPath();
                if(!"https".equals(uri.getScheme())||!"appassets.androidplatform.net".equals(uri.getHost())||relative==null||!relative.startsWith(PREFIX))return blocked();
                relative=relative.substring(PREFIX.length());
                if(relative.contains("..")||!relative.matches("[A-Za-z0-9_./-]+")||!relative.matches(".*\\.(html|js|css|woff2)"))return blocked();
                String mime=relative.endsWith(".js")?"application/javascript":relative.endsWith(".css")?"text/css":relative.endsWith(".woff2")?"font/woff2":"text/html";
                try{return new WebResourceResponse(mime,"UTF-8",context.getAssets().open("renderer/"+relative));}catch(Exception ignored){return blocked();}
            }
            @Override public boolean shouldOverrideUrlLoading(WebView view,WebResourceRequest request){
                Uri uri=request.getUrl();
                if(ORIGIN.equals(uri.getScheme()+"://"+uri.getHost())&&uri.getPath()!=null&&uri.getPath().startsWith(PREFIX))return !request.isForMainFrame()||!uri.getPath().equals(PREFIX+"index.html");
                if(request.isForMainFrame()&&request.hasGesture()&&("https".equals(uri.getScheme())||"http".equals(uri.getScheme())||"mailto".equals(uri.getScheme())))try{context.startActivity(new Intent(Intent.ACTION_VIEW,uri));}catch(Exception ignored){}
                return true;
            }
            @Override public void onPageFinished(WebView view,String url){if(!disposed&&url.equals(ORIGIN+PREFIX+"index.html")){loaded=true;apply();}}
        });
        setLayoutParams(new android.widget.LinearLayout.LayoutParams(-1,fitContent?initialHeight(markdown,initialHash):dp(28)));
        setMarkdown(markdown);loadUrl(ORIGIN+PREFIX+"index.html");
    }
    private static WebResourceResponse blocked(){return new WebResourceResponse("text/plain","UTF-8",403,"Blocked",Collections.emptyMap(),new ByteArrayInputStream(new byte[0]));}
    private int dp(int value){return Math.round(value*getResources().getDisplayMetrics().density);}
    void bindFiles(String chatId, org.json.JSONArray files) {
        boolean changed = !this.chatId.equals(chatId) || (linkFiles != files && !String.valueOf(linkFiles).equals(String.valueOf(files)));
        this.chatId = chatId;
        linkFiles = files;
        if (changed) {
            fileScope++;
            if (loaded) {
                revision++;
                apply();
            }
        } else {
            post(this::hideShownCards);
        }
    }
    void onMessageTap(Runnable action) { messageTap = action; }
    String markdown() { return source; }
    void copyBody() {
        if (disposed || !loaded) return;
        if (renderQueue.flush()) {
            removeCallbacks(renderFrame);
            renderLatest();
        }
        evaluateJavascript("window.CodexRich.copyBody()", null);
    }
    void setMarkdown(String markdown){setMarkdown(markdown,false);}
    void setMarkdown(String markdown,boolean streaming){
        if(disposed||source.equals(markdown)&&revision>0&&this.streaming==streaming)return;
        source=markdown;
        this.streaming=streaming;
        revision++;
        requestRender();
    }
    private void requestRender(){
        if(disposed)return;
        RichRenderQueue.Action action=renderQueue.request(loaded,streaming);
        if(action==RichRenderQueue.Action.RENDER_NOW){
            removeCallbacks(renderFrame);
            renderLatest();
        }else if(action==RichRenderQueue.Action.POST_FRAME){
            if(isAttachedToWindow())postOnAnimation(renderFrame);
            else renderQueue.detach();
        }
    }
    private void apply(){
        if(disposed)return;
        RichRenderQueue.Action action=renderQueue.request(loaded,false);
        if(action==RichRenderQueue.Action.RENDER_NOW){
            removeCallbacks(renderFrame);
            renderLatest();
        }
    }
    private void renderLatest(){
        if(disposed||!loaded)return;
        if (!shownPictures.isEmpty() && getParent() instanceof ViewGroup parent) {
            for (String id : shownPictures) {
                android.view.View card = parent.findViewWithTag("attachment:" + id);
                if (card != null) card.setVisibility(VISIBLE);
            }
        }
        shownPictures.clear();
        loadingPictures.clear();
        String quoted=JSONObject.quote(source).replace("\u2028","\\u2028").replace("\u2029","\\u2029");
        evaluateJavascript("window.CodexRich&&window.CodexRich.update("+quoted+","+dark+","+revision+","+(!fitContent)+","+streaming+","+fullscreenVisual+","+restoreFirstRender+","+fileScope+")",null);
        restoreFirstRender = false;
    }
    private final Set<String> shownPictures = new java.util.HashSet<>();
    private final Set<String> loadingPictures = new java.util.HashSet<>();

    @Override void onPreviewRestored() {
        if (loaded && !disposed && !streaming && !renderQueue.hasPending()) {
            evaluateJavascript("window.CodexRich?.restore()", null);
        }
    }
    private void hideShownCards() {
        if (disposed || !(getParent() instanceof ViewGroup parent)) return;
        for (String id : shownPictures) {
            android.view.View card = parent.findViewWithTag("attachment:" + id);
            if (card != null) card.setVisibility(GONE);
        }
    }

    private final class NativeCallbacks {
        @JavascriptInterface public void loadPicture(String path, int forRevision) {
            post(() -> {
                if (disposed || forRevision != revision || !(getContext() instanceof MainActivity host)) return;
                JSONObject file = ChatRows.linkedFile(linkFiles, path);
                if (file == null || !loadingPictures.add(path)) return;
                host.loadPicture(chatId, file, (mime, data) -> {
                    if (disposed || forRevision != revision) return;
                    loadingPictures.remove(path);
                    if (data == null) return;
                    evaluateJavascript("window.CodexRich.showPicture(" + JSONObject.quote(path) + "," + forRevision
                        + ",'" + mime + "','" + data + "')", null);
                });
            });
        }
        @JavascriptInterface public void pictureReady(String path, int forRevision) {
            post(() -> {
                if (disposed || forRevision != revision) return;
                JSONObject file = ChatRows.linkedFile(linkFiles, path);
                if (file == null) return;
                shownPictures.add(file.optString("id"));
                hideShownCards();
            });
        }
        @JavascriptInterface public void messageTapped(int forRevision) {
            post(() -> {
                if (!disposed && isAttachedToWindow() && revision == forRevision && messageTap != null) messageTap.run();
            });
        }
        @JavascriptInterface public void openChatFile(String path, int forRevision) {
            post(() -> {
                if (disposed || !isAttachedToWindow() || forRevision != revision) return;
                if (getContext() instanceof MainActivity host) {
                    host.openChatFile(chatId, ChatRows.linkedFile(linkFiles, path));
                }
            });
        }
        @JavascriptInterface public void heightChanged(int cssPixels,int forRevision){post(()->{
            if(disposed||!fitContent||forRevision!=revision||cssPixels<1)return;
            int height=dp(Math.min(cssPixels,32768));ViewGroup.LayoutParams params=getLayoutParams();
            if(!streaming)recordHeight(heightKey(source,null),height);
            if(params!=null&&Math.abs(params.height-height)>dp(1)){
                android.view.ViewParent parent=getParent();while(parent!=null&&!(parent instanceof TranscriptListView))parent=parent.getParent();
                if(parent instanceof TranscriptListView)((TranscriptListView)parent).contentWillChange();
                params.height=height;setLayoutParams(params);
            }
        });}
        @JavascriptInterface public void copyCode(String text){if(text==null||text.length()>2000000)return;post(()->{if(disposed)return;((ClipboardManager)getContext().getSystemService(Context.CLIPBOARD_SERVICE)).setPrimaryClip(ClipData.newPlainText("聊天内容",text));Toast.makeText(getContext(),"已复制",Toast.LENGTH_SHORT).show();});}
        @JavascriptInterface public void openVisual(String kind,String source){if(source==null||source.length()>1000000||!("svg".equals(kind)||"mermaid".equals(kind)))return;post(()->{
            if(disposed||!(getContext() instanceof android.app.Activity))return;
            android.app.Activity host=(android.app.Activity)getContext();
            UiPalette palette=UiPalette.of(host);
            UiKit ui=new UiKit(host,palette);
            android.app.Dialog dialog=new android.app.Dialog(host,palette.dark?R.style.AppTheme:R.style.AppThemeLight);
            android.widget.LinearLayout body=ui.vertical();
            body.setBackgroundColor(palette.background);
            body.setFitsSystemWindows(true);
            android.widget.LinearLayout bar=ui.toolbar("双指缩放查看图形",dialog::dismiss);
            bar.setPadding(ui.dp(8),ui.dp(6),ui.dp(12),ui.dp(6));
            body.addView(bar);
            RichMessageView web=new RichMessageView(host,"```"+kind+"\n"+source+"\n```",false);
            web.fullscreenVisual = true;
            body.addView(web,new android.widget.LinearLayout.LayoutParams(-1,0,1));
            dialog.setContentView(body);
            dialog.setOnDismissListener(d->web.dispose());
            dialog.show();
            if(dialog.getWindow()!=null){
                dialog.getWindow().setStatusBarColor(palette.background);
                dialog.getWindow().setNavigationBarColor(palette.background);
                dialog.getWindow().getDecorView().setSystemUiVisibility(palette.dark?0:android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR|android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
                dialog.getWindow().setLayout(-1,-1);
            }
        });}
        @JavascriptInterface public void saveResource(String name,String base64){if(disposed||base64==null||base64.length()>16000000||!("diagram.svg".equals(name)||"diagram.png".equals(name)))return;post(()->{if(!disposed&&getContext() instanceof MainActivity)((MainActivity)getContext()).saveVisual(name,base64);});}
        @JavascriptInterface public void openRemoteImage(String url){if(url==null||url.length()>4096)return;post(()->{if(!disposed&&getContext() instanceof MainActivity)((MainActivity)getContext()).openRemoteImage(url);});}
    }
    @Override protected void onAttachedToWindow(){
        super.onAttachedToWindow();
        if(!disposed){
            onResume();
            if(renderQueue.hasPending())requestRender();
            postInvalidateOnAnimation();
        }
    }
    @Override protected void onDetachedFromWindow(){
        if(!disposed){onPause();removeCallbacks(renderFrame);renderQueue.detach();}
        super.onDetachedFromWindow();
    }
    @Override void onDispose() {
        removeCallbacks(renderFrame);
        renderQueue.dispose();
        messageTap = null;
        linkFiles = null;
        removeJavascriptInterface("CodexNative");
    }
}
