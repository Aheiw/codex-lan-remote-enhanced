package dev.codexlan.remote;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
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

    private static final int PARTICLE_COUNT = 46;
    private static final int TRACK_FILL = Color.rgb(55, 126, 244);
    private static final int DOT_ACTIVE = Color.rgb(133, 176, 248);
    private static final int DOT_IDLE = Color.rgb(124, 124, 124);
    private static final int THUMB_RING = Color.rgb(202, 202, 202);
    private static final int[] ULTRA_COLORS = {0xff365fff, 0xff877dff, 0xffb787ff, 0xff7543ef, 0xff5335da};
    private static final int[] PERSISTENT_COLORS = {0xff342078, 0xff674296, 0xff865db8, 0xff573687, 0xff27135f};
    private static final float[] PARTICLE_U_BASE = new float[PARTICLE_COUNT];
    private static final float[] PARTICLE_Y_FACTOR = new float[PARTICLE_COUNT];
    private static final float[] PARTICLE_TWINKLE_PHASE = new float[PARTICLE_COUNT];
    private static final float[] PARTICLE_RADIUS_DP = new float[PARTICLE_COUNT];

    static {
        for (int i = 0; i < PARTICLE_COUNT; i++) {
            PARTICLE_U_BASE[i] = i * 0.618034f;
            PARTICLE_Y_FACTOR[i] = (float) Math.sin(i * 17.3) * 8.6f;
            PARTICLE_TWINKLE_PHASE[i] = i * 2.7f;
            PARTICLE_RADIUS_DP[i] = (i % 5 == 0) ? 1.2f : 0.65f;
        }
    }

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Listener listener;
    private final float density;
    private final boolean hasPersistent;
    private final int trackColor;
    private final UiIcon infinity = new UiIcon("infinity", 0xff552597);
    private final UiIcon idleInfinity = new UiIcon("infinity", 0xff686972);
    private final Matrix lightMatrix = new Matrix();
    private boolean cancelled;
    private int trackingStart;
    private boolean ultra;
    private boolean persistent;
    private boolean fast;
    private ValueAnimator particles;
    private ValueAnimator movement;
    private float phase, position;
    private LinearGradient ultraGlow, persistentGlow, light;

    EffortSlider(Context context, int count, int selected, boolean hasPersistent, Listener listener) {
        super(context);
        this.listener = listener;
        this.density = context.getResources().getDisplayMetrics().density;
        this.hasPersistent = hasPersistent;
        trackColor = UiPalette.of(context).dark ? 0xff49494e : 0xffe7e8ed;
        position = selected;
        setMax(Math.max(0, count - 1));
        setProgress(selected);
        int pad = Math.round(dp(16));
        setPadding(pad, 0, pad, 0);
        ColorDrawable thumb = new ColorDrawable(Color.TRANSPARENT);
        thumb.setBounds(0, 0, Math.round(dp(32)), Math.round(dp(32)));
        setThumb(thumb);
        setThumbOffset(pad);
        setSplitTrack(false);
        setBackground(null);
        setLayoutDirection(LAYOUT_DIRECTION_LTR);
        setEnabled(count > 1);
        setContentDescription("思考强度，左右滑动调整");
        setOnSeekBarChangeListener(new OnSeekBarChangeListener() {
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                moveTo(progress);
                listener.preview(progress);
            }
            @Override public void onStopTrackingTouch(SeekBar bar) {
                if (!cancelled) listener.commit(getProgress());
            }
        });
    }

    private void moveTo(int index) {
        if (movement != null) movement.cancel();
        if (!isShown() || !ValueAnimator.areAnimatorsEnabled()) {
            position = index;
            invalidate();
            return;
        }
        movement = ValueAnimator.ofFloat(position, index);
        movement.setDuration(155);
        movement.setInterpolator(new android.view.animation.DecelerateInterpolator());
        movement.addUpdateListener(value -> {
            position = (float) value.getAnimatedValue();
            invalidate();
        });
        movement.start();
    }

    void style(String effort, boolean fast) {
        ultra = "ultra".equals(effort);
        persistent = "persistent".equals(effort);
        this.fast = fast;
        String description = "思考强度，" + ModelPresentation.effort(effort);
        if (hasPersistent && !persistent) description += "，最右侧为 persistent";
        setContentDescription(description);
        effects();
        invalidate();
    }

    private void effects() {
        if ((!ultra && !persistent) || !isAttachedToWindow() || !isShown() || getWindowVisibility() != VISIBLE || !ValueAnimator.areAnimatorsEnabled()) {
            if (particles != null) {
                particles.cancel();
                particles = null;
            }
            return;
        }
        long duration = persistent ? 5600 : 7900;
        if (fast) duration = duration * 2 / 3;
        if (particles != null) {
            particles.setDuration(duration);
            return;
        }
        particles = ValueAnimator.ofFloat(0f, 1f);
        particles.setDuration(duration);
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
        if (movement != null) movement.end();
        if (particles != null) {
            particles.cancel();
            particles = null;
        }
        super.onDetachedFromWindow();
    }

    @Override public void onVisibilityAggregated(boolean visible) {
        super.onVisibilityAggregated(visible);
        effects();
    }

    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        effects();
    }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        float span = Math.max(1, trackEnd());
        ultraGlow = new LinearGradient(0, 0, span, 0, ULTRA_COLORS, null, Shader.TileMode.CLAMP);
        persistentGlow = new LinearGradient(0, 0, Math.max(1, w), 0, PERSISTENT_COLORS, null, Shader.TileMode.CLAMP);
        light = new LinearGradient(0, 0, span * .72f, 0, new int[]{0x00edceff, 0x6cd9b9ff, 0x00edceff}, null, Shader.TileMode.CLAMP);
    }

    private float trackEnd() {
        return hasPersistent && getMax() > 0 ? getWidth() - dp(42) : getWidth();
    }

    private float stop(float index) {
        int last = hasPersistent ? getMax() - 1 : getMax();
        float end = trackEnd() - dp(16);
        if (index > last) return end + (getWidth() - dp(16) - end) * (index - last);
        if (last <= 0) return end;
        return dp(16) + (end - dp(16)) * index / last;
    }

    // The separate infinity target is a fixed width. Map it and the regular stops
    // back to SeekBar's uniform range so dragging, tapping and keyboard input agree.
    private float seekCoordinate(float x) {
        int last = getMax() - 1;
        float end = stop(last);
        float index = x > end ? last + (x - end) / (stop(getMax()) - end)
            : last * (x - dp(16)) / Math.max(1, end - dp(16));
        return getPaddingLeft() + index * (getWidth() - getPaddingLeft() - getPaddingRight()) / getMax();
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            cancelled = false;
            trackingStart = getProgress();
        } else if (action == MotionEvent.ACTION_CANCEL) {
            cancelled = true;
        }
        boolean result;
        if (hasPersistent && getMax() > 0) {
            MotionEvent mapped = MotionEvent.obtain(event);
            mapped.setLocation(seekCoordinate(event.getX()), event.getY());
            result = super.onTouchEvent(mapped);
            mapped.recycle();
        } else result = super.onTouchEvent(event);
        if (action == MotionEvent.ACTION_CANCEL) setProgress(trackingStart);
        return result;
    }

    private float dp(float value) {
        return value * density;
    }

    @Override protected synchronized void onDraw(Canvas canvas) {
        float y = getHeight() / 2f;
        float x = stop(position);
        float halfTrack = dp(13);
        float end = Math.max(trackEnd(), x + dp(16));

        paint.setColor(trackColor);
        canvas.drawRoundRect(0, y - halfTrack, end, y + halfTrack, halfTrack, halfTrack, paint);

        canvas.save();
        canvas.clipRect(0, 0, x, getHeight());
        paint.setColor(TRACK_FILL);
        if (persistent || ultra) paint.setShader(persistent ? persistentGlow : ultraGlow);
        canvas.drawRoundRect(0, y - halfTrack, end, y + halfTrack, halfTrack, halfTrack, paint);
        paint.setShader(null);
        if (persistent || ultra) drawStars(canvas, end, y, halfTrack);
        canvas.restore();

        if (!persistent && !ultra) {
            int count = hasPersistent ? getMax() : getMax() + 1;
            for (int i = 0; i < count; i++) {
                paint.setColor(i <= getProgress() ? DOT_ACTIVE : DOT_IDLE);
                canvas.drawCircle(stop(i), y, dp(2.1f), paint);
            }
        }
        if (hasPersistent && !persistent) drawThumb(canvas, stop(getMax()), y, idleInfinity);
        drawThumb(canvas, x, y, persistent ? infinity : null);
    }

    private void drawThumb(Canvas canvas, float x, float y, UiIcon icon) {
        paint.setColor(THUMB_RING);
        canvas.drawCircle(x, y, dp(16), paint);
        paint.setColor(Color.WHITE);
        canvas.drawCircle(x, y, dp(15.4f), paint);
        if (icon != null) {
            int size = Math.round(dp(9));
            icon.setBounds(Math.round(x) - size, Math.round(y) - size, Math.round(x) + size, Math.round(y) + size);
            icon.draw(canvas);
        }
    }

    private void drawStars(Canvas canvas, float end, float y, float radius) {
        double angle = phase * Math.PI * 2;
        float sweep = (phase * 2f) % 1f;
        lightMatrix.setTranslate((sweep * 1.8f - .76f) * end, 0);
        light.setLocalMatrix(lightMatrix);
        paint.setShader(light);
        paint.setAlpha(persistent ? 205 + (int) (45 * Math.sin(angle * 2)) : 154);
        canvas.drawRoundRect(0, y - radius, end, y + radius, radius, radius, paint);
        paint.setShader(null);
        int count = persistent ? PARTICLE_COUNT : 23;
        for (int i = 0; i < count; i++) {
            float u = (PARTICLE_U_BASE[i] + phase) % 1f;
            float px = dp(10) + u * (end - dp(20));
            double wave = PARTICLE_TWINKLE_PHASE[i] + angle * (2 + i % 3);
            float py = y + dp(PARTICLE_Y_FACTOR[i] + (float) Math.sin(wave) * 1.4f);
            float twinkle = .55f + .42f * (float) Math.cos(wave);
            float size = dp(PARTICLE_RADIUS_DP[i] + (persistent ? .45f : .12f));
            paint.setColor(Color.argb((int) (240 * twinkle), 249, 237, 255));
            canvas.drawCircle(px, py, size, paint);
            if (i % 7 == 0 && twinkle > .6f) {
                float ray = size * (twinkle - .6f) * 7;
                canvas.drawLine(px - ray, py, px + ray, py, paint);
                canvas.drawLine(px, py - ray, px, py + ray, paint);
            }
        }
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
