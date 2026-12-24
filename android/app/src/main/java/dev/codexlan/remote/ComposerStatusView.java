package dev.codexlan.remote;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import org.json.JSONArray;
import org.json.JSONObject;

/** Fixed-height row below the composer so state changes never shift the input box. */
final class ComposerStatusView extends LinearLayout {
    private final UiKit ui;
    private final TextView label;
    private final AnimatedMark pulse;
    private JSONObject request;
    private String turnKey = "";
    private long turnStart;
    private String details = "";
    private android.app.AlertDialog detailDialog;
    private boolean persistent;
    private final Runnable tick = this::updateClocks;

    ComposerStatusView(UiKit ui) {
        super(ui.activity);
        this.ui = ui;
        setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        setVisibility(INVISIBLE);
        pulse = new AnimatedMark(getContext(), RequestStatus.color("requesting"));
        addView(pulse, new LayoutParams(ui.dp(15), ui.dp(15)));
        label = ui.text("", 11, ui.muted);
        label.setTextIsSelectable(false);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        label.setPadding(0, 0, ui.dp(3), 0);
        label.setFontFeatureSettings("tnum");
        addView(label, new LayoutParams(-2, -2));
    }

    @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        if (width != oldWidth && request != null) updateClocks();
    }

    void setStatusText(String value) {
        removeCallbacks(tick);
        request = null;
        persistent = false;
        turnKey = "";
        details = "";
        closeDetails();
        pulse.setVisibility(GONE);
        label.setText(value);
        setContentDescription(value);
        setVisibility(TextUtils.isEmpty(value) ? INVISIBLE : VISIBLE);
    }

    void showGeneration(JSONObject thread) {
        String active = MobileState.activeTurnId(thread);
        persistent = !active.isEmpty() && "persistent".equalsIgnoreCase(thread.optString("reasoningEffort"));
        String key = thread.optString("id") + ":" + active;
        if (!key.equals(turnKey)) {
            closeDetails();
            turnKey = key;
            turnStart = System.currentTimeMillis();
        }
        JSONArray turns = thread.optJSONArray("turns");
        JSONObject last = turns == null ? null : turns.optJSONObject(turns.length() - 1);
        if (last != null && active.equals(last.optString("id")) && last.optLong("startedAtMs") > 0) {
            turnStart = last.optLong("startedAtMs");
        }
        request = thread.optJSONObject("requestStatus");
        if (request == null) closeDetails();
        setVisibility(persistent || request != null ? VISIBLE : INVISIBLE);
        pulse.setVisibility(request == null ? GONE : VISIBLE);
        if (request != null) {
            pulse.color = RequestStatus.color(request.optString("phase"));
            pulse.invalidate();
        }
        updateClocks();
    }

    private void updateClocks() {
        removeCallbacks(tick);
        long now = System.currentTimeMillis();
        String timer = persistent ? "处理中 " + RequestStatus.duration(now - turnStart, true) : "";
        String value = details = timer;
        if (request != null) {
            String phase = RequestStatus.phase(request);
            value = getWidth() < ui.dp(260) ? RequestStatus.modelAndTime(request, now)
                : phase + " " + RequestStatus.metadata(request, now);
            if (value.isEmpty()) value = phase;
            details = RequestStatus.details(request, now) + (persistent ? "\n" + timer : "");
        }
        if (!value.contentEquals(label.getText())) label.setText(value);
        if (detailDialog != null) detailDialog.setMessage(details);
        String description = details;
        if (!description.contentEquals(getContentDescription() == null ? "" : getContentDescription())) setContentDescription(description);
        if (isShown() && (persistent || request != null)) postDelayed(tick, 500);
    }

    boolean showDetails() {
        if (request == null && !persistent) return false;
        if (!details.isEmpty() && detailDialog == null) {
            detailDialog = ui.showChatDialog(new android.app.AlertDialog.Builder(getContext()).setTitle("当前请求")
                .setMessage(details).setPositiveButton("关闭", null));
            detailDialog.setOnDismissListener(d -> { if (detailDialog == d) detailDialog = null; });
        }
        return true;
    }

    private void closeDetails() {
        if (detailDialog != null) detailDialog.dismiss();
        detailDialog = null;
    }

    @Override public void onVisibilityAggregated(boolean visible) {
        super.onVisibilityAggregated(visible);
        if (visible && (request != null || persistent)) updateClocks();
        else removeCallbacks(tick);
    }

    @Override protected void onDetachedFromWindow() {
        closeDetails();
        removeCallbacks(tick);
        super.onDetachedFromWindow();
    }

    static View pulseDot(Context context, int color) {
        return new AnimatedMark(context, color);
    }

    private static final class AnimatedMark extends View {
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        final ValueAnimator animator = ValueAnimator.ofFloat(0, 1);
        int color;
        float progress;

        AnimatedMark(Context context, int color) {
            super(context);
            this.color = color;
            animator.setDuration(1400);
            animator.setRepeatCount(ValueAnimator.INFINITE);
            animator.setInterpolator(new android.view.animation.LinearInterpolator());
            animator.addUpdateListener(a -> { progress = (float) a.getAnimatedValue(); invalidate(); });
        }

        @Override public void onVisibilityAggregated(boolean visible) {
            super.onVisibilityAggregated(visible);
            if (visible && ValueAnimator.areAnimatorsEnabled()) {
                if (!animator.isStarted()) animator.start();
            } else animator.cancel();
        }

        @Override protected void onDetachedFromWindow() {
            animator.cancel();
            super.onDetachedFromWindow();
        }

        @Override protected void onDraw(Canvas canvas) {
            paint.setColor(color);
            float radius = getWidth() / 2f;
            float wave = Math.min(1f, progress / .7f);
            paint.setAlpha((int) (90 * (1 - wave)));
            canvas.drawCircle(radius, radius, radius * (.41f + .59f * wave), paint);
            paint.setAlpha(255);
            canvas.drawCircle(radius, radius, radius * .41f, paint);
        }
    }
}
