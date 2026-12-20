package dev.codexlan.remote;

import android.animation.ValueAnimator;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.Map;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONObject;

/** One contiguous run of public summaries, at its original position in the transcript. */
final class InlineSummaryView extends LinearLayout {
    private final UiKit ui;
    private final LinearLayout header;
    private final ActivityStatusView title;
    private final TextView body;
    private final ImageView arrow;
    private final Handler revealHandler = new Handler(Looper.getMainLooper());
    private final Runnable revealTicker = this::revealNext;
    private boolean expanded;
    private final Map<String, Integer> progress;
    private float reveal;
    private ValueAnimator animation;
    private String identity = "";
    private CharSequence renderedText = "";
    private int visibleChars;
    private int charactersPerSecond = 60;
    private long lastRevealAt;

    InlineSummaryView(UiKit ui, Map<String, Integer> progress, Consumer<Boolean> onToggle) {
        super(ui.activity);
        this.ui = ui;
        this.progress = progress;
        setOrientation(VERTICAL);
        header = new LinearLayout(ui.activity);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setMinimumHeight(ui.dp(42));
        header.setBackground(ui.pressable(ui.rounded(Color.TRANSPARENT, 10), 10, false));
        title = new ActivityStatusView(ui);
        header.addView(title, new LayoutParams(0, -2, 1));
        arrow = new ImageView(ui.activity);
        arrow.setImageDrawable(new UiIcon("chevron", ui.muted));
        header.addView(arrow, new LayoutParams(ui.dp(15), ui.dp(15)));
        addView(header, new LayoutParams(-1, -2));

        body = ui.text("", 14, ui.palette.dark ? 0xffc3c4c8 : 0xff51555b);
        body.setLineSpacing(ui.dp(3), 1.08f);
        body.setPadding(ui.dp(13), ui.dp(2), ui.dp(6), ui.dp(10));
        LinearLayout content = new LinearLayout(ui.activity);
        content.setPadding(ui.dp(6), 0, 0, 0);
        android.view.View rule = new android.view.View(ui.activity);
        rule.setBackgroundColor(ui.palette.dark ? 0xff48484c : 0xffdedfe3);
        content.addView(rule, new LayoutParams(ui.dp(2), -1));
        content.addView(body, new LayoutParams(0, -2, 1));
        addView(content, new LayoutParams(-1, -2));
        setExpanded(false, false);
        header.setOnClickListener(v -> {
            boolean open = !expanded;
            onToggle.accept(open);
            setExpanded(open, true);
            if (open) showCurrentText();
        });
    }

    void bind(JSONObject data, Boolean choice, String key) {
        boolean live = data.optBoolean("live");
        JSONArray parts = data.optJSONArray("parts");
        StringBuilder raw = new StringBuilder();
        for (int i = 0; parts != null && i < parts.length(); i++) {
            if (i > 0) raw.append("\n\n");
            raw.append(parts.optString(i));
        }
        String nextRaw = raw.toString();
        String nextIdentity = key == null ? "" : key;
        boolean sameIdentity = nextIdentity.equals(identity);
        CharSequence nextRenderedText = DocumentStyle.render(nextRaw, ui.accent, ui.muted);
        int nextVisibleChars = sameIdentity
            ? SummaryReveal.retainVisible(renderedText, nextRenderedText, visibleChars)
            : Math.min(nextRenderedText.length(), progress.getOrDefault(nextIdentity, 0));
        identity = nextIdentity;
        renderedText = nextRenderedText;
        charactersPerSecond = SummaryReveal.speed(renderedText.length() - nextVisibleChars);
        if (live) title.showActivity(data.optString("label", "正在思考…"));
        else title.setStatusText("思考摘要");
        boolean open = choice != null ? choice : data.optBoolean("defaultOpen", live);
        if (expanded != open) setExpanded(open, false);
        visibleChars = nextVisibleChars;
        if (open) showCurrentText();
    }

    private void showCurrentText() {
        if (!ValueAnimator.areAnimatorsEnabled()) {
            revealHandler.removeCallbacks(revealTicker);
            visibleChars = renderedText.length();
        }
        visibleChars = Math.min(visibleChars, renderedText.length());
        showPrefix();
        scheduleReveal();
    }

    private void showPrefix() {
        visibleChars = SummaryReveal.boundary(renderedText, visibleChars);
        progress.put(identity, visibleChars);
        body.setText(renderedText.subSequence(0, visibleChars));
    }

    private boolean canReveal() {
        return expanded && isAttachedToWindow() && isShown() && getWindowVisibility() == VISIBLE;
    }

    private void scheduleReveal() {
        if (!canReveal() || visibleChars >= renderedText.length()) return;
        if (android.os.Build.VERSION.SDK_INT < 29 || !revealHandler.hasCallbacks(revealTicker)) {
            if (android.os.Build.VERSION.SDK_INT < 29) revealHandler.removeCallbacks(revealTicker);
            lastRevealAt = SystemClock.uptimeMillis();
            revealHandler.postDelayed(revealTicker, 32);
        }
    }

    private void revealNext() {
        if (!canReveal()) return;
        long now = SystemClock.uptimeMillis();
        visibleChars = SummaryReveal.advance(renderedText, visibleChars, now - lastRevealAt, charactersPerSecond);
        lastRevealAt = now;
        showPrefix();
        scheduleReveal();
    }

    private void refreshRevealVisibility(boolean visible) {
        // Visibility callbacks can run before this view's fields are initialized.
        if (revealHandler == null) return;
        revealHandler.removeCallbacks(revealTicker);
        if (visible) scheduleReveal();
    }

    private void setExpanded(boolean open, boolean animate) {
        if (animation != null) animation.cancel();
        expanded = open;
        if (!open) revealHandler.removeCallbacks(revealTicker);
        header.setContentDescription(open ? "收起思考摘要" : "展开思考摘要");
        float target = open ? 1f : 0f;
        if (!animate || !ValueAnimator.areAnimatorsEnabled()) {
            setReveal(target);
            return;
        }
        animation = ValueAnimator.ofFloat(reveal, target);
        animation.setDuration(190);
        animation.addUpdateListener(value -> setReveal((float) value.getAnimatedValue()));
        animation.start();
    }

    private void setReveal(float value) {
        reveal = value;
        arrow.setRotation(90 * value);
        getChildAt(1).setVisibility(value > 0 ? VISIBLE : GONE);
        getChildAt(1).setAlpha(value);
        requestLayout();
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        super.onMeasure(widthSpec, heightSpec);
        if (reveal > 0 && reveal < 1) {
            setMeasuredDimension(getMeasuredWidth(), header.getMeasuredHeight() + Math.round(getChildAt(1).getMeasuredHeight() * reveal));
        }
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        scheduleReveal();
    }

    @Override protected void onDetachedFromWindow() {
        revealHandler.removeCallbacks(revealTicker);
        if (animation != null && animation.isRunning()) animation.end();
        super.onDetachedFromWindow();
    }

    @Override public void onVisibilityAggregated(boolean visible) {
        super.onVisibilityAggregated(visible);
        refreshRevealVisibility(visible);
    }

    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        refreshRevealVisibility(visibility == VISIBLE);
    }
}
