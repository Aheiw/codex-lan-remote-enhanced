package dev.codexlan.remote;

import android.animation.ValueAnimator;
import android.graphics.Color;
import android.view.Gravity;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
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
    private JSONArray parts;
    private boolean expanded;
    private float reveal;
    private ValueAnimator animation;

    InlineSummaryView(UiKit ui, Consumer<Boolean> onToggle) {
        super(ui.activity);
        this.ui = ui;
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
        header.setOnClickListener(v -> {
            onToggle.accept(!expanded);
            setExpanded(!expanded, true);
        });
    }

    void bind(JSONObject data, Boolean choice) {
        boolean live = data.optBoolean("live");
        parts = data.optJSONArray("parts");
        if (live) title.showActivity(data.optString("label", "正在思考…"));
        else title.setStatusText("思考摘要");
        boolean open = choice != null ? choice : live;
        if (expanded == open && animation != null && animation.isRunning()) {
            if (open) updateText();
            return;
        }
        setExpanded(open, false);
    }

    private void updateText() {
        StringBuilder text = new StringBuilder();
        for (int i = 0; parts != null && i < parts.length(); i++) {
            if (i > 0) text.append("\n\n");
            text.append(parts.optString(i));
        }
        body.setText(DocumentStyle.render(text.toString(), ui.accent, ui.muted));
    }

    private void setExpanded(boolean open, boolean animate) {
        if (animation != null) animation.cancel();
        expanded = open;
        header.setContentDescription(open ? "收起思考摘要" : "展开思考摘要");
        if (open) updateText();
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

    @Override protected void onDetachedFromWindow() {
        if (animation != null && animation.isRunning()) animation.end();
        super.onDetachedFromWindow();
    }
}
