package dev.codexlan.remote;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;
import android.view.animation.DecelerateInterpolator;
import org.json.JSONObject;

/** Two compact activity-style rings; only animate when a quota value changes. */
final class UsageRingsView extends View {
    static final int OUTER = Color.rgb(48, 209, 88);
    static final int INNER = Color.rgb(10, 132, 255);
    private static final int IDLE_RING = Color.rgb(110, 110, 115);

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF bounds = new RectF();
    private final float density;
    private float outer = -1f;
    private float inner = -1f;
    private float targetOuter = -1f;
    private float targetInner = -1f;
    private boolean subdued;
    private ValueAnimator animator;

    UsageRingsView(Context context) {
        super(context);
        this.density = context.getResources().getDisplayMetrics().density;
        setFocusable(true);
        setClickable(true);
        paint.setStrokeCap(Paint.Cap.ROUND);
        setContentDescription("查看剩余额度");
    }

    void quota(JSONObject value, boolean online) {
        JSONObject primary = value == null ? null : value.optJSONObject("primary");
        JSONObject secondary = value == null ? null : value.optJSONObject("secondary");
        float nextOuter = UsagePresentation.remaining(primary);
        float nextInner = UsagePresentation.remaining(secondary);
        boolean dim = !online || value == null || value.optBoolean("stale");
        String label = "额度剩余，外环 "
            + UsagePresentation.period(primary, "短周期") + " " + UsagePresentation.percent(primary)
            + "，内环 "
            + UsagePresentation.period(secondary, "长周期") + " " + UsagePresentation.percent(secondary);
        setContentDescription(label + (dim ? "，非实时数据" : "") + "，点按查看详情");
        if (nextOuter == targetOuter && nextInner == targetInner) {
            if (subdued != dim) {
                subdued = dim;
                invalidate();
            }
            return;
        }
        subdued = dim;
        targetOuter = nextOuter;
        targetInner = nextInner;
        if (animator != null) animator.cancel();
        if (!isAttachedToWindow() || !ValueAnimator.areAnimatorsEnabled()) {
            outer = nextOuter;
            inner = nextInner;
            invalidate();
            return;
        }
        final float fromOuter = outer < 0f ? 0f : outer;
        final float fromInner = inner < 0f ? 0f : inner;
        animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(420);
        animator.setInterpolator(new DecelerateInterpolator());
        animator.addUpdateListener(v -> {
            float t = (float) v.getAnimatedValue();
            outer = nextOuter < 0f ? -1f : fromOuter + (nextOuter - fromOuter) * t;
            inner = nextInner < 0f ? -1f : fromInner + (nextInner - fromInner) * t;
            invalidate();
        });
        animator.start();
    }

    private void ring(Canvas canvas, float radius, float stroke, float value, int color) {
        float cx = getWidth() / 2f;
        float cy = getHeight() / 2f;
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(stroke);
        paint.setShader(null);
        paint.setColor(value < 0f ? IDLE_RING : color);
        paint.setAlpha(value < 0f ? 85 : (subdued ? 25 : 42));
        canvas.drawCircle(cx, cy, radius, paint);
        if (value < 0f) return;
        bounds.set(cx - radius, cy - radius, cx + radius, cy + radius);
        paint.setAlpha(subdued ? 110 : 255);
        if (value > 0f) canvas.drawArc(bounds, -90f, Math.min(360f, value * 3.6f), false, paint);
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float radius = Math.min(getWidth(), getHeight()) / 2f - 7f * density;
        ring(canvas, radius, 3.5f * density, outer, OUTER);
        ring(canvas, radius - 6f * density, 3.5f * density, inner, INNER);
        if (outer < 0f && inner < 0f) {
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1.5f * density);
            paint.setColor(Color.GRAY);
            paint.setAlpha(180);
            float cy = getHeight() / 2f;
            float cx = getWidth() / 2f;
            canvas.drawLine(cx - 2f * density, cy, cx + 2f * density, cy, paint);
        }
    }

    @Override protected void onDetachedFromWindow() {
        if (animator != null) animator.cancel();
        super.onDetachedFromWindow();
    }
}
