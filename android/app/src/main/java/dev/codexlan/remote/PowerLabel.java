package dev.codexlan.remote;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Shader;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.TextUtils;
import android.text.style.CharacterStyle;
import android.widget.TextView;

/** Keep the model and provider legible while only the effort label shimmers. */
final class PowerLabel extends TextView {
    private boolean highlighted, fast;
    private String name = "选择模型", effort = "";
    private ValueAnimator shimmer;
    private float phase;
    private LinearGradient shader;
    private int accent;
    private float labelStart, labelWidth;
    private final Matrix shaderMatrix = new Matrix();

    PowerLabel(Context context) {
        super(context);
    }

    static int effortColor(String effort, boolean dark) {
        switch (effort) {
            case "persistent": return dark ? 0xffd1acff : 0xff56249b;
            case "ultra": return dark ? 0xffbd91ff : 0xff7b35d8;
            default: return dark ? 0xff74acff : 0xff215fcb;
        }
    }

    void showModel(String model, String effort, boolean fast) {
        String next = model.isEmpty() ? "选择模型" : ModelPresentation.compactName(model);
        if (this.fast == fast && this.effort.equals(effort) && name.equals(next)) return;
        this.name = next;
        this.effort = effort;
        this.fast = fast;
        highlighted = !effort.isEmpty() && (fast || "ultra".equals(effort) || "persistent".equals(effort));
        fitLabel();
        refresh();
    }

    private int availableWidth;
    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int limit = MeasureSpec.getMode(widthSpec) == MeasureSpec.UNSPECIFIED ? 0 : MeasureSpec.getSize(widthSpec);
        if (limit != availableWidth) {
            availableWidth = limit;
            fitLabel();
        }
        super.onMeasure(widthSpec, heightSpec);
    }

    private void fitLabel() {
        String level = ModelPresentation.effort(effort);
        String gap = level.isEmpty() ? "" : "  ";
        String suffix = "  ⌄";
        int width = availableWidth - getCompoundPaddingLeft() - getCompoundPaddingRight() - 2;
        String visible = name;
        if (width > 0 && getPaint().measureText(name + gap + level + suffix) > width) {
            suffix = "";
            gap = level.isEmpty() ? "" : " ";
            float available=Math.max(0,width-getPaint().measureText(gap+level));
            visible = TextUtils.ellipsize(name, getPaint(), available, TextUtils.TruncateAt.MIDDLE).toString();
        }
        String prefix = visible.isEmpty() ? "" : visible + gap;
        String text = prefix + level + suffix;
        boolean dark = UiPalette.of(getContext()).dark;
        accent = effortColor(effort, dark);
        SpannableString styled = new SpannableString(text);
        if (highlighted) {
            labelStart = "\n".equals(gap) ? 0 : getPaint().measureText(prefix);
            labelWidth = Math.max(1, getPaint().measureText(level));
            int highlight = dark ? 0xfff9efff : 0xff8a50c3;
            shader = new LinearGradient(0, 0, labelWidth, 0, new int[]{accent, highlight, accent}, null, Shader.TileMode.CLAMP);
            styled.setSpan(new CharacterStyle() {
                @Override public void updateDrawState(TextPaint paint) {
                    paint.setColor(accent);
                    paint.setShader(shimmer == null ? null : shader);
                }
            }, prefix.length(), prefix.length() + level.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        setText(styled);
        invalidate();
    }

    private void refresh() {
        boolean animate = highlighted && isAttachedToWindow() && isShown() && getWindowVisibility() == VISIBLE && ValueAnimator.areAnimatorsEnabled();
        if (!animate) {
            if (shimmer != null) {
                shimmer.cancel();
                shimmer = null;
            }
            return;
        }
        if (shimmer != null) {
            shimmer.setDuration(fast ? 1100 : 1900);
            return;
        }
        shimmer = ValueAnimator.ofFloat(0, 1);
        shimmer.setDuration(fast ? 1100 : 1900);
        shimmer.setRepeatCount(ValueAnimator.INFINITE);
        shimmer.setInterpolator(new android.view.animation.LinearInterpolator());
        shimmer.addUpdateListener(v -> {
            phase = (float) v.getAnimatedValue();
            invalidate();
        });
        shimmer.start();
    }

    @Override protected void onDraw(Canvas canvas) {
        if (shimmer != null) {
            shaderMatrix.setTranslate(labelStart + (phase * 2 - 1) * labelWidth, 0);
            shader.setLocalMatrix(shaderMatrix);
        }
        super.onDraw(canvas);
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        refresh();
    }

    @Override protected void onDetachedFromWindow() {
        if (shimmer != null) {
            shimmer.cancel();
            shimmer = null;
        }
        super.onDetachedFromWindow();
    }

    @Override public void onVisibilityAggregated(boolean visible) {
        super.onVisibilityAggregated(visible);
        refresh();
    }

    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        refresh();
    }
}
