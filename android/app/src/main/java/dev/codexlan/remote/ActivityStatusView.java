package dev.codexlan.remote;

import android.animation.ValueAnimator;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Shader;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.TextView;

/** A single shimmer shared by activity, tool and reasoning-summary rows. */
final class ActivityStatusView extends LinearLayout {
    private final UiKit ui;
    private final TextView label;
    private final ValueAnimator animation = ValueAnimator.ofFloat(0f, 1f);
    private final Matrix shift = new Matrix();
    private LinearGradient shimmer;

    ActivityStatusView(UiKit ui) {
        super(ui.activity);
        this.ui = ui;
        setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        label = ui.text("", 14, ui.muted);
        label.setTextIsSelectable(false);
        label.setSingleLine(true);
        label.setEllipsize(android.text.TextUtils.TruncateAt.END);
        label.setPadding(ui.dp(4), ui.dp(4), ui.dp(4), ui.dp(4));
        addView(label, new LayoutParams(-2, -2));
        animation.setDuration(1550);
        animation.setRepeatCount(ValueAnimator.INFINITE);
        animation.setInterpolator(new android.view.animation.LinearInterpolator());
        animation.addUpdateListener(value -> {
            float phase = (float) value.getAnimatedValue();
            if (shimmer == null) return;
            shift.setTranslate((2 * phase - 1) * label.getWidth(), 0);
            shimmer.setLocalMatrix(shift);
            label.invalidate();
        });
    }

    void showActivity(String text) {
        boolean compacting = text.startsWith("正在压缩上下文");
        if (compacting) text = "正在压缩上下文 · 可能需要几分钟";
        if (shimmer != null && text.contentEquals(label.getText())) return;
        if (compacting) {
            UiIcon icon = new UiIcon("compact", ui.muted);
            icon.setBounds(0, 0, ui.dp(16), ui.dp(16));
            label.setCompoundDrawablesRelative(icon, null, null, null);
            label.setCompoundDrawablePadding(ui.dp(9));
            setPadding(ui.dp(4), 0, 0, 0);
        }
        label.setText(text);
        float width = Math.max(1, Math.min(ui.dp(224), label.getPaint().measureText(text)));
        int highlight = ui.palette.dark ? 0xfff2f2f3 : 0xffacb2b9;
        shimmer = new LinearGradient(0, 0, width, 0, new int[]{ui.muted, highlight, ui.muted}, null, Shader.TileMode.CLAMP);
        if (ValueAnimator.areAnimatorsEnabled()) label.getPaint().setShader(shimmer);
        startIfVisible();
    }

    void setStatusText(String text) {
        animation.cancel();
        shimmer = null;
        label.getPaint().setShader(null);
        label.setText(text);
    }

    private void startIfVisible() {
        if (shimmer != null && isShown() && isAttachedToWindow() && !animation.isStarted()
                && ValueAnimator.areAnimatorsEnabled()) animation.start();
    }

    @Override public void onVisibilityAggregated(boolean visible) {
        super.onVisibilityAggregated(visible);
        if (visible) startIfVisible();
        else animation.cancel();
    }

    @Override protected void onDetachedFromWindow() {
        animation.cancel();
        super.onDetachedFromWindow();
    }
}
