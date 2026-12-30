package dev.codexlan.remote;

import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

final class TranscriptSearchBar extends LinearLayout {
    private final View header;
    private final EditText input;
    private final TextView counter, preview, earlier;
    private final Button previous, next;
    private final ExecutorService worker;
    private final Supplier<List<ChatRows.Row>> source;
    private final IntSupplier firstVisible;
    private final Consumer<TranscriptSearch.Hit> jump;
    private List<TranscriptSearch.Hit> hits = Collections.emptyList();
    private int index = -1;
    private final TranscriptSearch.Session session = new TranscriptSearch.Session();
    private Future<?> scan;
    private final Runnable search = this::search;

    TranscriptSearchBar(UiKit ui, View header, ExecutorService worker, Supplier<List<ChatRows.Row>> source,
            IntSupplier firstVisible, Consumer<TranscriptSearch.Hit> jump, Runnable loadEarlier) {
        super(ui.activity);
        this.header = header;
        this.worker = worker;
        this.source = source;
        this.firstVisible = firstVisible;
        this.jump = jump;
        setOrientation(VERTICAL);
        setVisibility(GONE);
        LinearLayout controls = new LinearLayout(getContext());
        controls.setGravity(Gravity.CENTER_VERTICAL);
        input = ui.field("搜索聊天");
        input.setContentDescription("搜索已加载的消息");
        input.setPadding(ui.dp(10), 0, ui.dp(8), 0);
        input.setSaveEnabled(false);
        input.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        controls.addView(input, new LayoutParams(0, ui.dp(46), 1));
        previous = ui.icon("chevron", "上一条匹配消息", false);
        previous.setRotation(-90);
        next = ui.icon("chevron", "下一条匹配消息", false);
        next.setRotation(90);
        Button close = ui.icon("close", "关闭搜索", false);
        for (Button button : new Button[]{previous, next, close}) {
            button.setPadding(ui.dp(11), 0, ui.dp(11), 0);
            controls.addView(button, new LayoutParams(ui.dp(44), ui.dp(44)));
        }
        previous.setOnClickListener(v -> move(-1));
        next.setOnClickListener(v -> move(1));
        close.setOnClickListener(v -> close());
        addView(controls);
        LinearLayout details = new LinearLayout(getContext());
        details.setGravity(Gravity.CENTER_VERTICAL);
        counter = ui.text("", 12, ui.muted);
        counter.setTextIsSelectable(false);
        counter.setSingleLine(true);
        counter.setPadding(0, 0, ui.dp(8), 0);
        details.addView(counter);
        preview = ui.text("", 13, ui.muted);
        preview.setTextIsSelectable(false);
        preview.setMinHeight(ui.dp(40));
        preview.setGravity(Gravity.CENTER_VERTICAL);
        preview.setSingleLine(true);
        preview.setEllipsize(TextUtils.TruncateAt.END);
        preview.setOnClickListener(v -> move(0));
        details.addView(preview, new LayoutParams(0, -2, 1));
        earlier = ui.text("加载更早", 13, ui.accent);
        earlier.setTextIsSelectable(false);
        earlier.setMinHeight(ui.dp(40));
        earlier.setGravity(Gravity.CENTER);
        earlier.setPadding(ui.dp(8), 0, ui.dp(4), 0);
        earlier.setOnClickListener(v -> loadEarlier.run());
        details.addView(earlier);
        addView(details);
        input.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            public void onTextChanged(CharSequence s, int start, int before, int count) {}
            public void afterTextChanged(Editable text) { changed(); }
        });
        input.setOnEditorActionListener((v, action, event) -> {
            if (action != EditorInfo.IME_ACTION_SEARCH) return false;
            hideKeyboard();
            if (index >= 0) move(0);
            else if (scan == null) {
                removeCallbacks(search);
                search();
            }
            return true;
        });
    }

    void open() {
        header.setVisibility(GONE);
        setVisibility(VISIBLE);
        changed();
        input.requestFocus();
        input.post(() -> {
            if (getVisibility() == VISIBLE && input.hasFocus())
                getContext().getSystemService(InputMethodManager.class).showSoftInput(input, InputMethodManager.SHOW_IMPLICIT);
        });
    }

    private void hideKeyboard() {
        if (input.hasFocus()) getContext().getSystemService(InputMethodManager.class)
            .hideSoftInputFromWindow(input.getWindowToken(), 0);
    }

    boolean close() {
        if (getVisibility() != VISIBLE) return false;
        hideKeyboard();
        input.clearFocus();
        setVisibility(GONE);
        header.setVisibility(VISIBLE);
        input.setText("");
        return true;
    }

    void paging(boolean more, boolean loading, boolean failed) {
        earlier.setVisibility(more ? VISIBLE : GONE);
        earlier.setEnabled(!loading);
        earlier.setText(loading ? "加载中…" : failed ? "重新加载" : "加载更早");
    }

    void cancelJump() { session.cancelJump(); }

    private void changed() {
        removeCallbacks(search);
        if (scan != null) scan.cancel(true);
        scan = null;
        hits = Collections.emptyList();
        index = -1;
        session.change(getVisibility() == VISIBLE ? input.getText().toString() : "");
        display();
        if (session.refreshPending()) postDelayed(search, 180);
    }

    void rowsChanged() {
        if (session.rowsChanged() && scan == null) postDelayed(search, 350);
    }

    private void search() {
        if (getVisibility() != VISIBLE || scan != null) return;
        TranscriptSearch query = session.begin();
        if (query == null) return;
        List<ChatRows.Row> snapshot = source.get();
        scan = worker.submit(() -> {
            List<TranscriptSearch.Hit> result = query.find(snapshot);
            if (Thread.currentThread().isInterrupted()) return;
            post(() -> {
                if (!session.accepts(query)) return;
                scan = null;
                String selected = index < 0 ? null : hits.get(index).key();
                hits = result;
                index = TranscriptSearch.select(result, selected, firstVisible.getAsInt());
                boolean navigate = session.locating();
                session.cancelJump();
                display();
                if (session.refreshPending()) postDelayed(search, 350);
                if (navigate && index >= 0) jump.accept(hits.get(index));
            });
        });
    }

    private void move(int step) {
        index = TranscriptSearch.move(index, hits.size(), step);
        if (index < 0) return;
        hideKeyboard();
        display();
        jump.accept(hits.get(index));
    }

    private void display() {
        previous.setEnabled(index >= 0);
        next.setEnabled(index >= 0);
        counter.setVisibility(index < 0 ? GONE : VISIBLE);
        counter.setText(index < 0 ? "" : (index + 1) + "/" + hits.size());
        preview.setText(index >= 0 ? hits.get(index).preview() : input.getText().toString().trim().isEmpty()
            ? "" : session.locating() ? "搜索中…" : "已加载的消息中无匹配");
    }
}
