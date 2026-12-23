package dev.codexlan.remote;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PathMeasure;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import org.json.JSONArray;
import org.json.JSONObject;

/** The turn timer sits above the composer, the current request below it. */
final class ComposerStatusView extends FrameLayout {
    private final UiKit ui;
    private final LinearLayout processing, proxy, phaseRow;
    private final TextView idle, elapsed, phase, meta, lastError;
    private final AnimatedMark infinity, pulse;
    private JSONObject request;
    private String turnKey = "";
    private long turnStart;
    private String details = "";
    private android.app.AlertDialog detailDialog;
    private boolean stacked;
    private final Runnable tick = this::updateClocks;

    ComposerStatusView(UiKit ui, LinearLayout root) {
        super(ui.activity);
        this.ui = ui;
        setMinimumHeight(ui.dp(27));
        processing = new LinearLayout(getContext());
        processing.setGravity(Gravity.CENTER_VERTICAL);
        processing.setVisibility(GONE);
        LinearLayout.LayoutParams timer = new LinearLayout.LayoutParams(-2, -2);
        timer.gravity = Gravity.CENTER_HORIZONTAL;
        timer.topMargin = timer.bottomMargin = ui.dp(4);
        root.addView(processing, timer);
        android.graphics.drawable.GradientDrawable rim = ui.rounded(ui.background, 18);
        rim.setStroke(Math.max(1, ui.dp(1) / 2), ui.palette.dark ? 0xff424247 : 0xffe7e7ea);
        processing.setBackground(rim);
        processing.setPadding(ui.dp(9), 0, ui.dp(7), 0);
        infinity = new AnimatedMark(getContext(), true, ui.palette.dark ? 0xffc1abff : 0xff522392);
        processing.addView(infinity, new LinearLayout.LayoutParams(ui.dp(19), ui.dp(19)));
        processing.addView(text("处理中", 12, ui.foreground));
        elapsed = text("", 12, ui.muted);
        processing.addView(elapsed);
        proxy = row(Gravity.END | Gravity.CENTER_VERTICAL);
        proxy.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        phaseRow = new LinearLayout(getContext());
        phaseRow.setGravity(Gravity.CENTER_VERTICAL);
        proxy.addView(phaseRow);
        pulse = new AnimatedMark(getContext(), false, RequestStatus.color("requesting"));
        phaseRow.addView(pulse, new LinearLayout.LayoutParams(ui.dp(15), ui.dp(15)));
        phase = text("", 12, ui.foreground);
        phase.setPadding(0, 0, 0, 0);
        phase.setTypeface(android.graphics.Typeface.create("sans-serif-medium", 0));
        phaseRow.addView(phase);
        meta = text("", 11, ui.muted);
        meta.setPadding(ui.dp(4), 0, 0, 0);
        meta.setGravity(Gravity.END);
        proxy.addView(meta);
        lastError = text("", 11, ui.palette.dark ? 0xfff87171 : 0xffbf3939);
        lastError.setMaxWidth(ui.dp(160));
        proxy.addView(lastError);
        idle = text("", 12, ui.muted);
        idle.setGravity(Gravity.CENTER);
        addView(idle, new LayoutParams(-1, -2, Gravity.CENTER));
    }

    private LinearLayout row(int gravity) {
        LinearLayout row = new LinearLayout(getContext());
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setVisibility(GONE);
        row.setBaselineAligned(false);
        addView(row, new LayoutParams(-2, -2, gravity));
        return row;
    }

    private TextView text(String value, int size, int color) {
        TextView view = ui.text(value, size, color);
        view.setTextIsSelectable(false);
        view.setSingleLine(true);
        view.setEllipsize(TextUtils.TruncateAt.END);
        view.setPadding(ui.dp(3), ui.dp(4), ui.dp(3), ui.dp(4));
        view.setFontFeatureSettings("tnum");
        return view;
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec);
        boolean narrow = width < ui.dp(390);
        if (narrow != stacked) {
            stacked = narrow;
            proxy.setOrientation(stacked ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
            phase.setTextSize(stacked ? 11 : 12);
            meta.setTextSize(stacked ? 10 : 11);
            setMinimumHeight(ui.dp(stacked ? 36 : 27));
            updateClocks();
        }
        if (request != null) {
            lastError.setVisibility(stacked || lastError.length() == 0 ? GONE : VISIBLE);
        }
        super.onMeasure(widthSpec, heightSpec);
    }

    void setStatusText(String value) {
        setVisibility(TextUtils.isEmpty(value)?GONE:VISIBLE);
        removeCallbacks(tick);
        request = null;
        turnKey = "";
        details = "";
        closeDetails();
        processing.setVisibility(GONE);
        proxy.setVisibility(GONE);
        idle.setVisibility(VISIBLE);
        idle.setText(value);
        setContentDescription(value);
    }

    void showGeneration(JSONObject thread) {
        setVisibility(VISIBLE);
        String active = MobileState.activeTurnId(thread);
        boolean persistent = !active.isEmpty() && "persistent".equalsIgnoreCase(thread.optString("reasoningEffort"));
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
        idle.setVisibility(GONE);
        processing.setVisibility(persistent ? VISIBLE : GONE);
        request = thread.optJSONObject("requestStatus");
        if (request == null) closeDetails();
        proxy.setVisibility(request == null ? GONE : VISIBLE);
        if (request != null) {
            pulse.color = RequestStatus.color(request.optString("phase"));
            pulse.invalidate();
            phase.setText(RequestStatus.phase(request));
            String error = request.optString("lastError");
            lastError.setText(error.isEmpty() ? "" : "上次 " + error);
        }
        updateClocks();
    }

    private void updateClocks() {
        removeCallbacks(tick);
        long now = System.currentTimeMillis();
        boolean persistent = processing.getVisibility() == VISIBLE;
        if (persistent) {
            String time = RequestStatus.duration(now - turnStart, true);
            if (!time.contentEquals(elapsed.getText())) elapsed.setText(time);
        }
        details = "";
        if (request != null) {
            String full = RequestStatus.metadata(request, now);
            String value = stacked ? RequestStatus.modelAndTime(request, now) : full;
            if (!value.contentEquals(meta.getText())) meta.setText(value);
            details = RequestStatus.details(request, now);
            if (detailDialog != null) detailDialog.setMessage(details);
        }
        String description = details;
        if (!description.contentEquals(getContentDescription() == null ? "" : getContentDescription())) setContentDescription(description);
        if (isShown() && (persistent || request != null)) postDelayed(tick, 500);
    }

    boolean showDetails() {
        if (idle.getVisibility() == VISIBLE) return false;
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
        if (visible && idle.getVisibility() != VISIBLE) updateClocks();
        else removeCallbacks(tick);
    }

    @Override protected void onDetachedFromWindow() {
        closeDetails();
        removeCallbacks(tick);
        super.onDetachedFromWindow();
    }

    static View pulseDot(Context context, int color) {
        return new AnimatedMark(context, false, color);
    }

    private static final class AnimatedMark extends View {
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Path loop = new Path(), trail = new Path();
        final PathMeasure measure = new PathMeasure();
        final boolean infinity;
        final ValueAnimator animator = ValueAnimator.ofFloat(0, 1);
        int color;
        float progress;

        AnimatedMark(Context context, boolean infinity, int color) {
            super(context);
            this.infinity = infinity;
            this.color = color;
            if (infinity) {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(1.85f);
                paint.setStrokeCap(Paint.Cap.ROUND);
                loop.moveTo(12, 12);
                loop.cubicTo(16, 6, 22, 6, 22, 12);
                loop.cubicTo(22, 18, 16, 18, 12, 12);
                loop.cubicTo(8, 6, 2, 6, 2, 12);
                loop.cubicTo(2, 18, 8, 18, 12, 12);
                loop.close();
                measure.setPath(loop, true);
            }
            animator.setDuration(infinity ? 2000 : 1400);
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
            if (!infinity) {
                float radius = getWidth() / 2f;
                float wave = Math.min(1f, progress / .7f);
                paint.setAlpha((int) (90 * (1 - wave)));
                canvas.drawCircle(radius, radius, radius * (.41f + .59f * wave), paint);
                paint.setAlpha(255);
                canvas.drawCircle(radius, radius, radius * .41f, paint);
                return;
            }
            canvas.scale(getWidth() / 24f, getHeight() / 24f);
            paint.setAlpha(100);
            canvas.drawPath(loop, paint);
            float length = measure.getLength();
            float start = (progress + .04f) % 1f;
            float end = start + .21f;
            trail.rewind();
            measure.getSegment(start * length, Math.min(1f, end) * length, trail, true);
            if (end > 1f) measure.getSegment(0, (end - 1f) * length, trail, true);
            paint.setAlpha(255);
            canvas.drawPath(trail, paint);
        }
    }
}
