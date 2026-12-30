package dev.codexlan.remote;

import android.content.*;
import android.widget.*;
import android.view.ActionMode;
import android.view.Menu;
import android.view.MenuItem;
import java.util.regex.*;

/** Plain text stays native; rich messages use the bundled offline renderer. */
final class MessageBody {
    private static final Pattern RICH_LINE_START = Pattern.compile("(?m)^\\s{0,3}(?:#{1,6}\\s|>\\s|[-+*]\\s|\\d+[.)]\\s|---+\\s*$|~{3,})");

    private static int dp(Context c, int n) {
        return Math.round(c.getResources().getDisplayMetrics().density * n);
    }

    static void add(Context context, LinearLayout parent, String body, int foreground, int muted) {
        add(context, parent, body, foreground, muted, false, null);
    }

    static RichMessageView add(Context context, LinearLayout parent, String body, int foreground, int muted, boolean streaming, RichMessageView reusable) {
        return add(context, parent, body, foreground, muted, streaming, reusable, null);
    }

    static RichMessageView add(Context context, LinearLayout parent, String body, int foreground, int muted,
                               boolean streaming, RichMessageView reusable, RichTextHints.Hint hint) {
        if (streaming || (hint == null ? needsRich(body) : hint.heightHash != null)) {
            RichMessageView view = reusable;
            if (view != null && view.isShown()) view = null;
            if (view != null) {
                if (view.getParent() instanceof android.view.ViewGroup) {
                    ((android.view.ViewGroup) view.getParent()).removeView(view);
                }
            } else {
                view = new RichMessageView(context, body, true, hint == null ? null : hint.heightHash);
            }
            view.setMarkdown(body, streaming);
            parent.addView(view);
            return view;
        }
        String trimmed = body.trim();
        if (trimmed.isEmpty()) return null;
        TextView text = new TextView(context);
        text.setText(DocumentStyle.render(trimmed, UiPalette.of(context).accent, muted));
        text.setTextColor(foreground);
        text.setTextSize(16);
        text.setLineSpacing(dp(context, 3), 1.12f);
        text.setTextIsSelectable(true);
        enableQuote(text);
        text.setPadding(0, dp(context, 6), 0, dp(context, 8));
        parent.addView(text);
        return null;
    }

    static String quoteBlock(String selection) {
        if (selection == null || selection.trim().isEmpty()) return "";
        String lines = selection.trim().replace("\r\n", "\n").replace('\r', '\n');
        return "> " + lines.replace("\n", "\n> ") + "\n\n";
    }

    static void enableQuote(TextView text) {
        if (!(text.getContext() instanceof MainActivity activity)) return;
        text.setCustomSelectionActionModeCallback(new ActionMode.Callback() {
            private MenuItem quote;
            private java.util.function.Consumer<String> target;
            public boolean onCreateActionMode(ActionMode mode, Menu menu) {
                target = activity.quoteTarget();
                quote = menu.add(Menu.NONE, Menu.NONE, 0, "引用");
                quote.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS);
                return true;
            }
            public boolean onPrepareActionMode(ActionMode mode, Menu menu) { return false; }
            public void onDestroyActionMode(ActionMode mode) { quote = null; target = null; }
            public boolean onActionItemClicked(ActionMode mode, MenuItem item) {
                if (item != quote) return false;
                int start = text.getSelectionStart();
                int end = text.getSelectionEnd();
                if (start < 0 || end < 0) return false;
                String selection = text.getText().subSequence(Math.min(start, end), Math.max(start, end)).toString();
                java.util.function.Consumer<String> recipient = target;
                mode.finish();
                if (recipient != null) recipient.accept(selection);
                return true;
            }
        });
    }

    static String fnv1a64Hex(String value) {
        long hash = 0xcbf29ce484222325L;
        for (int i = 0; i < value.length(); i++) {
            hash ^= value.charAt(i);
            hash *= 0x100000001b3L;
        }
        return Long.toHexString(hash);
    }

    static int estimateHeightDp(String markdown, int widthDp) {
        int contentWidth = Math.max(180, widthDp - 88);
        int columns = Math.max(24, (int) (contentWidth / 8.5f));
        int lines = 0, extraDp = 44;
        boolean inFence = false, inVisual = false;
        for (String line : markdown.split("\n", -1)) {
            String trimmed = line.trim();
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                if (!inFence) {
                    inFence = true;
                    extraDp += 36;
                    String lang = trimmed.substring(3).trim().toLowerCase(java.util.Locale.ROOT);
                    if ("mermaid".equals(lang) || "svg".equals(lang)) {
                        inVisual = true;
                        extraDp += 180;
                    }
                } else {
                    inFence = false;
                    inVisual = false;
                }
                lines++;
                continue;
            }
            if (inVisual) continue;
            if (trimmed.startsWith("$$") || "\\[".equals(trimmed) || "\\]".equals(trimmed)) extraDp += 20;
            else if (trimmed.startsWith("#")) extraDp += 10;
            else if (trimmed.isEmpty()) {
                extraDp += 8;
                continue;
            }
            int cols = 0;
            for (int i = 0; i < line.length(); i++) cols += line.charAt(i) > 0x2E7F ? 2 : 1;
            lines += Math.max(1, (cols + columns - 1) / columns);
        }
        return Math.min(2400, Math.max(56, lines * 24 + extraDp));
    }

    static RichMessageView findRich(android.view.View root) {
        if (root instanceof RichMessageView) return (RichMessageView) root;
        if (root instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) {
                RichMessageView found = findRich(group.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    static boolean needsRich(String text) {
        return text.indexOf('$') >= 0
            || text.contains("\\(")
            || text.contains("\\[")
            || text.contains("`")
            || text.contains("*")
            || text.contains("__")
            || text.contains("~~")
            || text.contains("](")
            || text.contains("|")
            || RICH_LINE_START.matcher(text).find();
    }

    static boolean update(android.view.View root, String text, boolean streaming) {
        RichMessageView view = findRich(root);
        if (view == null) return false;
        view.setMarkdown(text, streaming);
        return true;
    }

    static void dispose(android.view.View root) {
        PreviewWebView.visit(root, PreviewWebView::dispose);
    }
}
