package dev.codexlan.remote;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.TextView;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.json.JSONObject;

/** A single floating toolbar keeps both sides of the conversation at their reading position. */
final class MessageActions implements View.OnAttachStateChangeListener {
    private final UiKit ui;
    private final Predicate<JSONObject> canEdit;
    private final Consumer<JSONObject> edit;
    private View selected;
    private JSONObject selectedUser;
    private boolean hasPencil;
    private PopupWindow toolbar, menu;

    MessageActions(UiKit ui, Predicate<JSONObject> canEdit, Consumer<JSONObject> edit) {
        this.ui = ui;
        this.canEdit = canEdit;
        this.edit = edit;
    }

    void bind(LinearLayout card, View body, String text, TranscriptListView transcript, JSONObject user) {
        Runnable toggle = () -> {
            if (body instanceof TextView nativeText && nativeText.hasSelection()) return;
            if (selected == card) dismiss();
            else show(card, body, text, transcript, user);
        };
        if (body instanceof RichMessageView rich) {
            rich.onMessageTap(toggle);
        } else {
            // Selectable text otherwise consumes the first tap to gain focus on UP.
            body.setOnTouchListener((view, event) -> {
                if (event.getActionMasked() == MotionEvent.ACTION_DOWN && !view.isFocused()) view.requestFocus();
                return false;
            });
            body.setOnClickListener(v -> toggle.run());
        }
        card.setOnClickListener(v -> toggle.run());
    }

    void sync() {
        if (selectedUser != null && hasPencil != canEdit.test(selectedUser)) dismiss();
    }

    private String formatTime(long time) {
        ZonedDateTime date = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault());
        LocalDate today = LocalDate.now();
        String pattern = date.getYear() == today.getYear() ? "M月d日 HH:mm" : "yyyy年M月d日 HH:mm";
        if (date.toLocalDate().isAfter(today.minusDays(7)) && !date.toLocalDate().isAfter(today)) pattern = "EEEE HH:mm";
        return date.format(DateTimeFormatter.ofPattern(pattern, Locale.SIMPLIFIED_CHINESE));
    }

    private Button actionButton(String name, String description) {
        Button button = ui.icon(name, description, false);
        UiIcon icon = new UiIcon(name, ui.muted);
        icon.setBounds(0, 0, ui.dp(18), ui.dp(18));
        button.setCompoundDrawables(icon, null, null, null);
        return button;
    }

    private void show(View card, View body, String text, TranscriptListView transcript, JSONObject user) {
        dismiss();
        Rect bounds = new Rect(), viewport = new Rect();
        if (!card.getGlobalVisibleRect(bounds) || !transcript.getGlobalVisibleRect(viewport)) return;
        selected = card;
        selectedUser = user;
        hasPencil = user != null && canEdit.test(user);
        selected.addOnAttachStateChangeListener(this);
        LinearLayout bar = new LinearLayout(ui.activity);
        android.graphics.drawable.GradientDrawable background = ui.rounded(ui.palette.dark ? 0xff303134 : Color.WHITE, 21);
        background.setStroke(1, ui.palette.dark ? 0x32ffffff : 0x20000000);
        bar.setBackground(background);
        bar.setClipToOutline(true);
        Button copy = actionButton("copy", "复制正文");
        Button more = actionButton("more", "更多消息操作");
        int size = ui.dp(42);
        int gap = ui.dp(4);
        int width = size * (hasPencil ? 3 : 2);
        long timestamp = user == null ? 0 : user.optLong("startedAtMs");
        if (timestamp > 0 && viewport.width() > width + gap * 2) {
            TextView date = ui.text(formatTime(timestamp), 12, ui.muted);
            date.setTextIsSelectable(false);
            date.setSingleLine(true);
            date.setGravity(Gravity.CENTER_VERTICAL);
            date.setPadding(ui.dp(14), 0, ui.dp(3), 0);
            date.setAutoSizeTextTypeUniformWithConfiguration(9, 12, 1, android.util.TypedValue.COMPLEX_UNIT_SP);
            int available = viewport.width() - width - gap * 2;
            int dateWidth = Math.min(available, (int) Math.ceil(date.getPaint().measureText(date.getText().toString())) + ui.dp(20));
            bar.addView(date, dateWidth, size);
            width += dateWidth;
        }
        bar.addView(copy, size, size);
        if (hasPencil) {
            Button pencil = actionButton("edit", "编辑历史消息");
            pencil.setOnClickListener(v -> {
                dismiss();
                edit.accept(user);
            });
            bar.addView(pencil, size, size);
        }
        bar.addView(more, size, size);
        copy.setOnClickListener(v -> {
            if (body instanceof RichMessageView rich) rich.copyBody();
            else copyText(text);
            dismiss();
        });
        more.setOnClickListener(v -> showMenu(more, body, text));
        toolbar = new PopupWindow(bar, width, size, false);
        toolbar.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        toolbar.setElevation(ui.dp(6));
        toolbar.setInputMethodMode(PopupWindow.INPUT_METHOD_NOT_NEEDED);
        int x = Math.max(viewport.left, bounds.right - width - gap);
        int y = Math.min(bounds.bottom + gap, viewport.bottom - size - gap);
        if (y < bounds.bottom && bounds.top - size - gap >= viewport.top) y = bounds.top - size - gap;
        toolbar.showAtLocation(card, Gravity.TOP | Gravity.LEFT, x, Math.max(viewport.top, y));
        bar.setAlpha(0f);
        bar.setTranslationY(ui.dp(4));
        bar.animate().alpha(1f).translationY(0).setDuration(130).start();
    }

    private void showMenu(View anchor, View body, String text) {
        if (selected == null || !selected.isAttachedToWindow() || menu != null) return;
        TextView markdown = ui.text("复制 Markdown", 15, ui.foreground);
        markdown.setTextIsSelectable(false);
        markdown.setGravity(Gravity.CENTER);
        markdown.setMinHeight(ui.dp(50));
        markdown.setBackground(ui.pressable(ui.rounded(ui.palette.dark ? 0xff343638 : Color.WHITE, 15), 15, false));
        markdown.setOnClickListener(v -> {
            copyText(body instanceof RichMessageView rich ? rich.markdown() : text);
            dismiss();
        });
        // The button supplies the position. A popup cannot host another window.
        menu = AnchoredMenu.show(ui.activity, anchor, markdown, ui.dp(178), false, selected);
        menu.setOnDismissListener(this::dismiss);
    }

    private void copyText(String text) {
        ui.activity.getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("聊天内容", text));
        if (Build.VERSION.SDK_INT < 33) ui.toast("已复制");
    }

    void touch(MotionEvent event) {
        if (selected == null || event.getActionMasked() != MotionEvent.ACTION_DOWN) return;
        Rect bounds = new Rect();
        if (!selected.getGlobalVisibleRect(bounds) || !bounds.contains((int) event.getX(), (int) event.getY())) dismiss();
    }

    void dismiss() {
        if (selected != null) selected.removeOnAttachStateChangeListener(this);
        selected = null;
        selectedUser = null;
        if (menu != null) {
            menu.setOnDismissListener(null);
            menu.dismiss();
            menu = null;
        }
        if (toolbar != null) {
            toolbar.dismiss();
            toolbar = null;
        }
    }

    @Override public void onViewAttachedToWindow(View view) {}
    @Override public void onViewDetachedFromWindow(View view) { dismiss(); }
}
