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
import java.util.ArrayList;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;
import org.json.JSONObject;

/** Offline, sandboxed message renderer. Markdown never supplies executable code. */
final class RichMessageView extends WebView {
    private static final String ORIGIN="https://appassets.androidplatform.net";
    private static final String PREFIX="/assets/renderer/";
    private static final Set<RichMessageView> active=Collections.newSetFromMap(new WeakHashMap<>());
    private String source="";
    private boolean loaded,disposed,dark,streaming;
    private static final java.util.Map<String,Integer> heights=new java.util.LinkedHashMap<String,Integer>(96,.75f,true){protected boolean removeEldestEntry(java.util.Map.Entry<String,Integer> entry){return size()>96;}};
    private String heightKey(){return getResources().getDisplayMetrics().widthPixels+":"+dark+":"+source.length()+":"+source.hashCode();}
    private int initialHeight(String markdown){
        Integer cached=heights.get(getResources().getDisplayMetrics().widthPixels+":"+dark+":"+markdown.length()+":"+markdown.hashCode());if(cached!=null)return cached;
        float density=getResources().getDisplayMetrics().density;int columns=Math.max(16,(int)((getResources().getDisplayMetrics().widthPixels/density-88)/9));int lines=0;
        for(String line:markdown.split("\n",-1))lines+=Math.max(1,(line.codePointCount(0,line.length())+columns-1)/columns);
        return dp(Math.min(800,Math.max(44,lines*26+24)));
    }
    private final boolean fitContent;
    private int revision;

    RichMessageView(Context context,String markdown) {
        this(context,markdown,true);
    }
    @SuppressLint({"SetJavaScriptEnabled","JavascriptInterface"})
    RichMessageView(Context context,String markdown,boolean fitContent) {
        super(context);this.fitContent=fitContent;active.add(this);dark=UiPalette.of(context).dark;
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
        setLayoutParams(new android.widget.LinearLayout.LayoutParams(-1,fitContent?initialHeight(markdown):dp(28)));
        setMarkdown(markdown);loadUrl(ORIGIN+PREFIX+"index.html");
    }
    private static WebResourceResponse blocked(){return new WebResourceResponse("text/plain","UTF-8",403,"Blocked",Collections.emptyMap(),new ByteArrayInputStream(new byte[0]));}
    private int dp(int value){return Math.round(value*getResources().getDisplayMetrics().density);}
    void setMarkdown(String markdown){setMarkdown(markdown,false);}
    void setMarkdown(String markdown,boolean streaming){if(disposed||source.equals(markdown)&&revision>0&&this.streaming==streaming)return;source=markdown;this.streaming=streaming;revision++;if(loaded)apply();}
    private void apply(){if(disposed)return;String quoted=JSONObject.quote(source).replace("\u2028","\\u2028").replace("\u2029","\\u2029");evaluateJavascript("window.CodexRich&&window.CodexRich.update("+quoted+","+dark+","+revision+","+(!fitContent)+","+streaming+")",null);}
    private final class NativeCallbacks {
        @JavascriptInterface public void heightChanged(int cssPixels,int forRevision){post(()->{
            if(disposed||!fitContent||forRevision!=revision||cssPixels<1)return;
            int height=dp(Math.min(cssPixels,32768));ViewGroup.LayoutParams params=getLayoutParams();
            if(!streaming)heights.put(heightKey(),height);
            if(params!=null&&Math.abs(params.height-height)>dp(1)){
                android.view.ViewParent parent=getParent();while(parent!=null&&!(parent instanceof TranscriptListView))parent=parent.getParent();
                if(parent instanceof TranscriptListView)((TranscriptListView)parent).contentWillChange();
                params.height=height;setLayoutParams(params);
            }
        });}
        @JavascriptInterface public void copyCode(String text){if(text==null||text.length()>2000000)return;post(()->{if(disposed)return;((ClipboardManager)getContext().getSystemService(Context.CLIPBOARD_SERVICE)).setPrimaryClip(ClipData.newPlainText("聊天内容",text));Toast.makeText(getContext(),"已复制",Toast.LENGTH_SHORT).show();});}
        @JavascriptInterface public void openVisual(String kind,String source){if(source==null||source.length()>1000000||!("svg".equals(kind)||"mermaid".equals(kind)))return;post(()->{
            if(disposed||!(getContext() instanceof android.app.Activity))return;
            android.app.Dialog dialog=new android.app.Dialog(getContext(),android.R.style.Theme_Material_NoActionBar);
            android.widget.LinearLayout body=new android.widget.LinearLayout(getContext());body.setOrientation(android.widget.LinearLayout.VERTICAL);body.setBackgroundColor(dark?0xff1b1b1b:0xfffafcfb);
            android.widget.Button close=new android.widget.Button(getContext());close.setText("关闭 · 双指缩放查看图形");body.addView(close);close.setOnClickListener(v->dialog.dismiss());
            RichMessageView web=new RichMessageView(getContext(),"```"+kind+"\n"+source+"\n```",false);body.addView(web,new android.widget.LinearLayout.LayoutParams(-1,0,1));dialog.setContentView(body);dialog.setOnDismissListener(d->web.dispose());dialog.show();if(dialog.getWindow()!=null)dialog.getWindow().setLayout(-1,-1);
        });}
        @JavascriptInterface public void saveResource(String name,String base64){if(disposed||base64==null||base64.length()>16000000||!("diagram.svg".equals(name)||"diagram.png".equals(name)))return;post(()->{if(!disposed&&getContext() instanceof MainActivity)((MainActivity)getContext()).saveVisual(name,base64);});}
        @JavascriptInterface public void openRemoteImage(String url){if(url==null||url.length()>4096)return;post(()->{if(!disposed&&getContext() instanceof MainActivity)((MainActivity)getContext()).openRemoteImage(url);});}
    }
    @Override protected void onAttachedToWindow(){super.onAttachedToWindow();if(!disposed)onResume();}
    @Override protected void onDetachedFromWindow(){if(!disposed)onPause();super.onDetachedFromWindow();}
    void dispose(){if(disposed)return;disposed=true;active.remove(this);stopLoading();removeJavascriptInterface("CodexNative");if(getParent() instanceof ViewGroup)((ViewGroup)getParent()).removeView(this);destroy();}
    static void release(Context context){for(RichMessageView view:new ArrayList<>(active))if(view.getContext()==context)view.dispose();}
}
