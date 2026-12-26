package dev.codexlan.remote;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebView;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.Consumer;

/** A cached chat preview can return to the screen without another page load. */
abstract class PreviewWebView extends WebView {
    private static final Set<PreviewWebView> active = Collections.newSetFromMap(new WeakHashMap<>());
    boolean disposed;
    private boolean wasVisible;
    private long presentation;

    PreviewWebView(Context context) {
        super(context);
        active.add(this);
    }

    static <T extends PreviewWebView> Map<String,T> cache(int limit) {
        return new LinkedHashMap<String,T>(limit, .75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<String,T> eldest) {
                if (size() <= limit) return false;
                // Attached previews still belong to their row until it is recycled.
                T view = eldest.getValue();
                if (view.getParent() == null) view.dispose();
                return true;
            }
            @Override public void clear() {
                for (T view : new ArrayList<>(values())) view.dispose();
                super.clear();
            }
        };
    }

    static void release(Context context) {
        for (PreviewWebView view : new ArrayList<>(active)) {
            if (view.getContext() == context) view.dispose();
        }
    }

    static void visit(View root, Consumer<PreviewWebView> action) {
        if (root instanceof PreviewWebView preview) action.accept(preview);
        else if (root instanceof ViewGroup group) {
            // Recycling can remove the visited child from its parent.
            for (int i = group.getChildCount() - 1; i >= 0; i--) visit(group.getChildAt(i), action);
        }
    }

    final void dispose() {
        if (disposed) return;
        disposed = true;
        presentation++;
        active.remove(this);
        stopLoading();
        onDispose();
        if (getParent() instanceof ViewGroup parent) parent.removeView(this);
        destroy();
    }

    abstract void onDispose();

    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (disposed || visibility != VISIBLE || !isAttachedToWindow()) {
            presentation++;
            return;
        }
        if (wasVisible) {
            onPreviewRestored();
            postVisualStateCallback(++presentation, new VisualStateCallback() {
                @Override public void onComplete(long id) {
                    if (id == presentation && isAttachedToWindow()) postInvalidateOnAnimation();
                }
            });
        }
        wasVisible = true;
    }

    void onPreviewRestored() {}

    @Override public void onFinishTemporaryDetach() {
        super.onFinishTemporaryDetach();
        postInvalidateOnAnimation();
    }
}
