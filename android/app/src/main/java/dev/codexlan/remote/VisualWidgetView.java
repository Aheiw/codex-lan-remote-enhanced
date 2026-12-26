package dev.codexlan.remote;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Sandboxed inline renderer for Codex HTML/SVG visualization fragments. */
final class VisualWidgetView extends PreviewWebView {
    private static final String ORIGIN = "https://appassets.androidplatform.net";
    private static final String PREFIX = "/assets/visualize/";
    private static final Set<String> ALLOWED_CDN_HOSTS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "cdnjs.cloudflare.com",
        "cdn.jsdelivr.net",
        "esm.sh",
        "unpkg.com",
        "fonts.googleapis.com",
        "fonts.gstatic.com",
        "fonts.bunny.net"
    )));
    private static final String COMPONENT_HOST = "persistent.oaistatic.com";
    private static final String COMPONENT_PREFIX = "/plugins/visualize/";
    private static final String CSP = "default-src 'none'; "
        + "script-src 'self' 'unsafe-inline' 'unsafe-eval' 'wasm-unsafe-eval' blob: data: https://cdnjs.cloudflare.com https://cdn.jsdelivr.net https://esm.sh https://unpkg.com https://persistent.oaistatic.com; "
        + "style-src 'self' 'unsafe-inline' blob: data: https://cdnjs.cloudflare.com https://cdn.jsdelivr.net https://esm.sh https://unpkg.com https://fonts.googleapis.com https://fonts.bunny.net https://persistent.oaistatic.com; "
        + "img-src 'self' blob: data: https://cdnjs.cloudflare.com https://cdn.jsdelivr.net https://esm.sh https://unpkg.com https://persistent.oaistatic.com; "
        + "font-src blob: data: https://cdnjs.cloudflare.com https://cdn.jsdelivr.net https://esm.sh https://unpkg.com https://fonts.gstatic.com https://fonts.bunny.net; "
        + "media-src blob: data:; "
        + "worker-src blob:; "
        + "connect-src blob: data:; "
        + "frame-src 'none'; "
        + "object-src 'none'; "
        + "base-uri 'none'; "
        + "form-action 'none'";
    private static final Pattern CALENDAR_TAG = Pattern.compile("\\bviz-calendar(?![-\\w])", Pattern.CASE_INSENSITIVE);
    private static final Pattern DASH_SOURCES_TAG = Pattern.compile("<dash-sources\\b", Pattern.CASE_INSENSITIVE);
    private static volatile String cachedKitTemplate;

    private final boolean fitContent;
    private final boolean dark;
    private String fragment = "";
    private volatile byte[] documentBytes = new byte[0];
    private volatile ChatFiles.HtmlAssets imageAssets;
    private Runnable reload;
    private int revision;

    @SuppressLint({"SetJavaScriptEnabled", "JavascriptInterface"})
    VisualWidgetView(Context context, boolean fitContent) {
        super(context);
        this.fitContent = fitContent;
        this.dark = UiPalette.of(context).dark;
        setBackgroundColor(Color.TRANSPARENT);
        setVerticalScrollBarEnabled(!fitContent);
        setHorizontalScrollBarEnabled(!fitContent);
        setOverScrollMode(fitContent ? OVER_SCROLL_NEVER : OVER_SCROLL_IF_CONTENT_SCROLLS);
        setFocusable(true);
        WebSettings settings = getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        settings.setDomStorageEnabled(false);
        settings.setDatabaseEnabled(false);
        settings.setGeolocationEnabled(false);
        settings.setBlockNetworkLoads(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setSupportMultipleWindows(false);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        if (!fitContent) {
            settings.setBuiltInZoomControls(true);
            settings.setDisplayZoomControls(false);
            settings.setSupportZoom(true);
        }
        settings.setTextZoom(100);
        settings.setDefaultTextEncodingName("UTF-8");
        addJavascriptInterface(new HostCallbacks(), "CodexVisualHost");
        setWebViewClient(new WebViewClient() {
            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
                String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
                String path = uri.getPath();
                if ("https".equals(scheme) && "appassets.androidplatform.net".equals(host) && path != null && path.startsWith(PREFIX)) {
                    String relative = path.substring(PREFIX.length());
                    if ("host.html".equals(relative)) {
                        return new WebResourceResponse("text/html", "UTF-8", new ByteArrayInputStream(documentBytes));
                    }
                    ChatFiles.HtmlAssets assets = imageAssets;
                    if (assets != null && !request.isForMainFrame() && "GET".equals(request.getMethod())
                            && relative.matches("(?i).+\\.(png|jpe?g|webp|gif|svg|ico|avif)")) {
                        return assets.response(relative);
                    }
                    if (relative.contains("..") || !relative.matches("[A-Za-z0-9_./-]+") || !relative.matches(".*\\.(html|js|css|woff2)")) {
                        return blocked();
                    }
                    String mime = relative.endsWith(".js") ? "application/javascript" : relative.endsWith(".css") ? "text/css" : relative.endsWith(".woff2") ? "font/woff2" : "text/html";
                    try {
                        return new WebResourceResponse(mime, "UTF-8", context.getAssets().open("visualize/" + relative));
                    } catch (Exception ignored) {
                        return blocked();
                    }
                }
                if ("data".equals(scheme) || "blob".equals(scheme)) {
                    return null;
                }
                if ("https".equals(scheme) && (ALLOWED_CDN_HOSTS.contains(host) || (COMPONENT_HOST.equals(host) && path != null && path.startsWith(COMPONENT_PREFIX)))) {
                    return null;
                }
                return blocked();
            }

            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (ORIGIN.equals(uri.getScheme() + "://" + uri.getHost()) && (PREFIX + "host.html").equals(uri.getPath())) {
                    return false;
                }
                if (request.isForMainFrame() && request.hasGesture() && ("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()))) {
                    try {
                        context.startActivity(new Intent(Intent.ACTION_VIEW, uri));
                    } catch (Exception ignored) {}
                }
                return true;
            }
        });
        setLayoutParams(new LinearLayout.LayoutParams(-1, fitContent ? dp(140) : -1));
    }

    private static WebResourceResponse blocked() {
        return new WebResourceResponse("text/plain", "UTF-8", 403, "Blocked", Collections.emptyMap(), new ByteArrayInputStream(new byte[0]));
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    String getFragment() {
        return fragment;
    }

    boolean isDarkTheme() {
        return dark;
    }

    boolean isBoundTo(Runnable binding) {
        return !disposed && reload == binding;
    }

    void setImageAssets(ChatFiles.HtmlAssets assets) {
        if (imageAssets != null) imageAssets.close();
        imageAssets = assets;
    }

    @Override void onPreviewRestored() {
        if (disposed) return;
        if (fragment.isEmpty()) {
            if (reload != null) reload.run();
        } else {
            evaluateJavascript("window.restoreCodexVisual?.()", null);
        }
    }

    void setFragment(String htmlFragment) {
        String next = htmlFragment == null ? "" : htmlFragment;
        if (disposed || (revision > 0 && fragment.equals(next))) return;
        fragment = next;
        revision++;
        documentBytes = buildDocument(next, dark, revision, !fitContent, getContext()).getBytes(StandardCharsets.UTF_8);
        loadUrl(ORIGIN + PREFIX + "host.html?rev=" + revision);
    }

    private static String kitTemplate(Context context) {
        String existing = cachedKitTemplate;
        if (existing != null) return existing;
        try (InputStream in = context.getAssets().open("visualize/visualize.html")) {
            byte[] buf = new byte[4096];
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            existing = new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception ignored) {
            existing = "<!--__INLINE_VISUALIZATION_FRAGMENT__-->";
        }
        cachedKitTemplate = existing;
        return existing;
    }

    private static String buildDocument(String fragment, boolean dark, int revision, boolean padded, Context context) {
        String themeVars = dark
            ? ":root{color-scheme:dark !important;--background:rgb(27 27 27);--foreground:rgb(242 242 242);--card:rgb(36 37 37);--card-foreground:rgb(242 242 242);--popover:rgb(45 45 45);--popover-foreground:rgb(242 242 242);--primary:rgb(131 195 255);--primary-foreground:rgb(13 13 13);--secondary:rgb(54 54 54);--secondary-foreground:rgb(242 242 242);--muted:rgba(255,255,255,0.10);--muted-foreground:rgba(255,255,255,0.58);--accent:rgb(13 39 63);--accent-foreground:rgb(131 195 255);--destructive:rgb(255 133 73);--border:rgba(255,255,255,0.12);--input:rgba(255,255,255,0.14);--ring:rgba(131,195,255,0.76);--viz-series-1:rgb(131 195 255);--viz-series-2:rgb(245 154 86);--viz-series-3:rgb(116 213 139);--viz-series-4:rgb(240 143 192);--viz-series-5:rgb(170 145 239);--viz-series-6:rgb(90 203 194);--font-size-base:15px;background-color:transparent !important;}"
            : ":root{color-scheme:light !important;--background:rgb(255 255 255);--foreground:rgb(26 28 31);--card:rgb(246 247 246);--card-foreground:rgb(26 28 31);--popover:rgb(255 255 255);--popover-foreground:rgb(26 28 31);--primary:rgb(51 156 255);--primary-foreground:rgb(255 255 255);--secondary:rgb(245 246 246);--secondary-foreground:rgb(26 28 31);--muted:rgba(26,28,31,0.08);--muted-foreground:rgba(26,28,31,0.56);--accent:rgb(229 242 255);--accent-foreground:rgb(51 156 255);--destructive:rgb(226 85 7);--border:rgba(26,28,31,0.10);--input:rgba(26,28,31,0.14);--ring:rgb(51 156 255);--viz-series-1:rgb(51 156 255);--viz-series-2:rgb(243 136 59);--viz-series-3:rgb(93 201 119);--viz-series-4:rgb(235 119 177);--viz-series-5:rgb(155 121 236);--viz-series-6:rgb(58 185 177);--font-size-base:15px;background-color:transparent !important;}";
        String bodyPad = padded ? "12px 14px 28px" : "2px 0 4px";
        StringBuilder helpers = new StringBuilder();
        if (CALENDAR_TAG.matcher(fragment).find()) {
            helpers.append("<script src=\"").append(ORIGIN).append(PREFIX).append("calendar.js\"></script>");
        }
        if (DASH_SOURCES_TAG.matcher(fragment).find()) {
            helpers.append("<script src=\"").append(ORIGIN).append(PREFIX).append("dashboard-sources.js\"></script>");
        }
        String kit = kitTemplate(context);
        String inner = kit.contains("<!--__INLINE_VISUALIZATION_FRAGMENT__-->")
            ? kit.replace("<!--__INLINE_VISUALIZATION_FRAGMENT__-->", helpers + fragment)
            : helpers + fragment + kit;
        return "<!doctype html><html data-visualize-standalone data-theme=\"" + (dark ? "dark" : "light") + "\">"
            + "<head><meta charset=\"utf-8\">"
            + "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">"
            + "<meta name=\"referrer\" content=\"no-referrer\">"
            + "<meta name=\"codex-visual-dark\" content=\"" + (dark ? "1" : "0") + "\">"
            + "<meta name=\"codex-visual-rev\" content=\"" + revision + "\">"
            + "<meta http-equiv=\"Content-Security-Policy\" content=\"" + CSP + "\">"
            + "<link rel=\"stylesheet\" href=\"" + ORIGIN + PREFIX + "visualize.css\">"
            + "<style>" + themeVars + "html{background:transparent !important}html>body{margin:0;padding:" + bodyPad + " !important;background:transparent !important;overflow-x:hidden}#codex-visual-stage{display:flow-root;width:100%;min-width:0}</style>"
            + "</head><body>"
            + "<script type=\"application/json\" id=\"codex-visualization-widget-state\">{\"widgetState\":null,\"statePersistence\":\"none\"}</script>"
            + "<script src=\"" + ORIGIN + PREFIX + "visualize-host.js\"></script>"
            + "<script src=\"" + ORIGIN + PREFIX + "standalone-host-bridge.js\"></script>"
            + "<div id=\"codex-visual-stage\">" + inner + "</div>"
            + "</body></html>";
    }

    private final class HostCallbacks {
        @JavascriptInterface public void heightChanged(int cssPixels, int forRevision) {
            post(() -> {
                if (disposed || !fitContent || forRevision != revision || cssPixels < 1) return;
                int height = dp(Math.min(cssPixels, 32768));
                ViewGroup.LayoutParams params = getLayoutParams();
                if (params != null && Math.abs(params.height - height) > dp(1)) {
                    android.view.ViewParent parent = getParent();
                    while (parent != null && !(parent instanceof TranscriptListView)) {
                        parent = parent.getParent();
                    }
                    if (parent instanceof TranscriptListView) {
                        ((TranscriptListView) parent).contentWillChange();
                    }
                    params.height = height;
                    setLayoutParams(params);
                }
            });
        }
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (!disposed) onResume();
    }

    @Override protected void onDetachedFromWindow() {
        if (!disposed) onPause();
        super.onDetachedFromWindow();
    }

    @Override void onDispose() {
        reload = null;
        setImageAssets(null);
        removeJavascriptInterface("CodexVisualHost");
    }

    static int count(View root) {
        if (root instanceof VisualWidgetView) return 1;
        int total = 0;
        if (root instanceof ViewGroup group)
            for (int i = 0; i < group.getChildCount(); i++) total += count(group.getChildAt(i));
        return total;
    }

    private static void openFullscreen(Activity host, String title, String fragment, ChatFiles.HtmlAssets assets) {
        if (host == null || host.isDestroyed() || fragment == null || fragment.isEmpty()) return;
        UiPalette palette = UiPalette.of(host);
        UiKit ui = new UiKit(host, palette);
        Dialog dialog = new Dialog(host, palette.dark ? R.style.AppTheme : R.style.AppThemeLight);
        LinearLayout body = ui.vertical();
        body.setBackgroundColor(palette.background);
        body.setFitsSystemWindows(true);
        String barTitle = (title == null || title.trim().isEmpty()) ? "可视化图表" : title.trim();
        LinearLayout bar = ui.toolbar(barTitle, dialog::dismiss);
        bar.setPadding(ui.dp(8), ui.dp(6), ui.dp(12), ui.dp(6));
        body.addView(bar);
        VisualWidgetView web = new VisualWidgetView(host, false);
        if (assets != null) web.setImageAssets(assets.fork());
        web.setFragment(fragment);
        body.addView(web, new LinearLayout.LayoutParams(-1, 0, 1));
        dialog.setContentView(body);
        dialog.setOnDismissListener(d -> web.dispose());
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setStatusBarColor(palette.background);
            dialog.getWindow().setNavigationBarColor(palette.background);
            dialog.getWindow().getDecorView().setSystemUiVisibility(
                palette.dark ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            );
            dialog.getWindow().setLayout(-1, -1);
        }
    }

    static View wrapInlineCard(Activity activity, String title, VisualWidgetView widget, TextView status, Runnable onReload) {
        widget.reload = onReload;
        UiPalette palette = UiPalette.of(activity);
        float density = activity.getResources().getDisplayMetrics().density;
        int dp4 = Math.round(4 * density), dp8 = Math.round(8 * density), dp10 = Math.round(10 * density), dp32 = Math.round(32 * density);

        LinearLayout container = new LinearLayout(activity);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(dp10, dp8, dp10, dp10);
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(palette.dark ? Color.rgb(33, 34, 34) : Color.rgb(247, 248, 247));
        bg.setCornerRadius(Math.round(14 * density));
        bg.setStroke(Math.max(1, Math.round(density)), palette.dark ? Color.rgb(55, 57, 56) : Color.rgb(224, 229, 226));
        container.setBackground(bg);

        LinearLayout header = new LinearLayout(activity);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp4, 0, 0, dp4);

        TextView heading = new TextView(activity);
        heading.setText(title == null || title.trim().isEmpty() ? "可视化图表" : title.trim());
        heading.setTextSize(12);
        heading.setTextColor(palette.muted);
        heading.setSingleLine(true);
        heading.setEllipsize(android.text.TextUtils.TruncateAt.END);
        header.addView(heading, new LinearLayout.LayoutParams(0, -2, 1));

        ImageButton expand = new ImageButton(activity);
        expand.setImageDrawable(new UiIcon("expand", palette.muted));
        expand.setContentDescription("全屏查看可视化");
        expand.setTooltipText("全屏查看");
        expand.setPadding(dp8, dp8, dp8, dp8);
        expand.setBackgroundColor(Color.TRANSPARENT);
        expand.setOnClickListener(v -> {
            String src = widget.getFragment();
            if (src != null && !src.isEmpty()) {
                openFullscreen(activity, heading.getText().toString(), src, widget.imageAssets);
            } else if (onReload != null) {
                onReload.run();
            }
        });
        header.addView(expand, new LinearLayout.LayoutParams(dp32, dp32));
        container.addView(header);

        if (status != null) {
            if (status.getParent() instanceof ViewGroup) ((ViewGroup) status.getParent()).removeView(status);
            container.addView(status);
        }

        if (widget.getParent() instanceof ViewGroup) {
            ((ViewGroup) widget.getParent()).removeView(widget);
        }
        container.addView(widget);
        return container;
    }
}
