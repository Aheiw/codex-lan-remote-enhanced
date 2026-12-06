package dev.codexlan.remote;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Shader;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.animation.LinearInterpolator;
import android.widget.SeekBar;

/** Native SeekBar semantics with the compact segmented desktop appearance. */
final class EffortSlider extends SeekBar {
    interface Listener {
        void preview(int index);
        void commit(int index);
    }

    private static final int PARTICLE_COUNT = 20;
    private static final int TRACK_BG = Color.rgb(70, 70, 70);
    private static final int TRACK_FILL = Color.rgb(55, 126, 244);
    private static final int DOT_ACTIVE = Color.rgb(133, 176, 248);
    private static final int DOT_IDLE = Color.rgb(124, 124, 124);
    private static final int THUMB_RING = Color.rgb(202, 202, 202);
    private static final int[] GLOW_COLORS = {
        Color.rgb(45, 91, 218),
        Color.rgb(165, 115, 250),
        Color.rgb(135, 100, 238)
    };
    private static final float[] PARTICLE_U_BASE = new float[PARTICLE_COUNT];
    private static final float[] PARTICLE_Y_FACTOR = new float[PARTICLE_COUNT];
    private static final float[] PARTICLE_TWINKLE_PHASE = new float[PARTICLE_COUNT];
    private static final float[] PARTICLE_RADIUS_DP = new float[PARTICLE_COUNT];

    static {
        for (int i = 0; i < PARTICLE_COUNT; i++) {
            PARTICLE_U_BASE[i] = i * 0.173f;
            PARTICLE_Y_FACTOR[i] = (float) Math.sin(i * 17.3) * 7f;
            PARTICLE_TWINKLE_PHASE[i] = i * 2.7f;
            PARTICLE_RADIUS_DP[i] = (i % 5 == 0) ? 1.2f : 0.65f;
        }
    }

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Listener listener;
    private final float density;
    private boolean cancelled;
    private int trackingStart;
    private boolean ultra;
    private boolean fast;
    private ValueAnimator particles;
    private float phase;
    private LinearGradient glow;

    EffortSlider(Context context, int count, int selected, Listener listener) {
        super(context);
        this.listener = listener;
        this.density = context.getResources().getDisplayMetrics().density;
        setMax(Math.max(0, count - 1));
        setProgress(selected);
        int pad = Math.round(dp(16));
        setPadding(pad, 0, pad, 0);
        ColorDrawable thumb = new ColorDrawable(Color.TRANSPARENT);
        thumb.setBounds(0, 0, Math.round(dp(32)), Math.round(dp(32)));
        setThumb(thumb);
        setThumbOffset(pad);
        setSplitTrack(false);
        setEnabled(count > 1);
        setContentDescription("思考强度，左右滑动调整");
        setOnSeekBarChangeListener(new OnSeekBarChangeListener() {
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                listener.preview(progress);
            }
            @Override public void onStopTrackingTouch(SeekBar bar) {
                if (!cancelled) listener.commit(getProgress());
            }
        });
    }

    void ultra(boolean value) {
        if (ultra == value) return;
        ultra = value;
        effects();
        invalidate();
    }

    void fast(boolean value) {
        if (fast == value) return;
        fast = value;
        effects();
        invalidate();
    }

    private void effects() {
        if (!ultra || !isAttachedToWindow() || getWindowVisibility() != VISIBLE || !ValueAnimator.areAnimatorsEnabled()) {
            if (particles != null) {
                particles.cancel();
                particles = null;
            }
            return;
        }
        if (particles != null) {
            particles.setDuration(fast ? 1400 : 2600);
            return;
        }
        particles = ValueAnimator.ofFloat(0f, 1f);
        particles.setDuration(fast ? 1400 : 2600);
        particles.setRepeatCount(ValueAnimator.INFINITE);
        particles.setInterpolator(new LinearInterpolator());
        particles.addUpdateListener(v -> {
            phase = (float) v.getAnimatedValue();
            invalidate();
        });
        particles.start();
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        effects();
    }

    @Override protected void onDetachedFromWindow() {
        if (particles != null) {
            particles.cancel();
            particles = null;
        }
        super.onDetachedFromWindow();
    }

    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        effects();
    }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        glow = new LinearGradient(0, 0, Math.max(1, w), 0, GLOW_COLORS, null, Shader.TileMode.CLAMP);
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            cancelled = false;
            trackingStart = getProgress();
        } else if (action == MotionEvent.ACTION_CANCEL) {
            cancelled = true;
        }
        boolean result = super.onTouchEvent(event);
        if (action == MotionEvent.ACTION_CANCEL) setProgress(trackingStart);
        return result;
    }

    private float dp(float value) {
        return value * density;
    }

    @Override protected synchronized void onDraw(Canvas canvas) {
        float left = getPaddingLeft();
        float right = getWidth() - getPaddingRight();
        float y = getHeight() / 2f;
        float x = getMax() == 0 ? (left + right) / 2f : left + (right - left) * getProgress() / getMax();
        float halfTrack = dp(14);

        paint.setColor(TRACK_BG);
        canvas.drawRoundRect(0, y - halfTrack, getWidth(), y + halfTrack, halfTrack, halfTrack, paint);

        canvas.save();
        canvas.clipRect(0, 0, x, getHeight());
        paint.setColor(TRACK_FILL);
        if (ultra) paint.setShader(glow);
        canvas.drawRoundRect(0, y - halfTrack, getWidth(), y + halfTrack, halfTrack, halfTrack, paint);
        paint.setShader(null);
        if (ultra) {
            float speed = fast ? 1.4f : 0.7f;
            float innerSpan = getWidth() - dp(24);
            float xStart = dp(12);
            double phaseRad = phase * Math.PI * 2.0;
            for (int i = 0; i < PARTICLE_COUNT; i++) {
                float u = (PARTICLE_U_BASE[i] + phase * speed) % 1f;
                float px = xStart + u * innerSpan;
                float py = y + dp(PARTICLE_Y_FACTOR[i]);
                float twinkle = 0.35f + 0.65f * (float) Math.abs(Math.sin(PARTICLE_TWINKLE_PHASE[i] + phaseRad));
                paint.setColor(Color.argb((int) (210 * twinkle), 237, 223, 255));
                canvas.drawCircle(px, py, dp(PARTICLE_RADIUS_DP[i]), paint);
            }
        }
        canvas.restore();

        float dotRadius = dp(2.2f);
        for (int i = 0; i <= getMax(); i++) {
            float dot = getMax() == 0 ? x : left + (right - left) * i / getMax();
            paint.setColor(i <= getProgress() ? DOT_ACTIVE : DOT_IDLE);
            canvas.drawCircle(dot, y, dotRadius, paint);
        }

        paint.setColor(THUMB_RING);
        canvas.drawCircle(x, y, dp(16), paint);
        paint.setColor(Color.WHITE);
        canvas.drawCircle(x, y, dp(15.4f), paint);
    }

    @Override public boolean onKeyUp(int keyCode, KeyEvent event) {
        boolean handled = super.onKeyUp(keyCode, event);
        if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
            listener.commit(getProgress());
        }
        return handled;
    }

    @Override public boolean performAccessibilityAction(int action, Bundle arguments) {
        int before = getProgress();
        boolean result = super.performAccessibilityAction(action, arguments);
        if (result && getProgress() != before) listener.commit(getProgress());
        return result;
    }
}
