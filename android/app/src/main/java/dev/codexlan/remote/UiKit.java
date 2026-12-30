package dev.codexlan.remote;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/** Shared native view builders and adaptive theme surfaces for MainActivity and its controllers. */
final class UiKit {
    final Activity activity;
    final UiPalette palette;
    final int background, foreground, muted, accent;

    UiKit(Activity activity, UiPalette palette) {
        this.activity = activity;
        this.palette = palette;
        this.background = palette.background;
        this.foreground = palette.foreground;
        this.muted = palette.muted;
        this.accent = palette.accent;
    }

    int dp(int value) {
        return (int) (activity.getResources().getDisplayMetrics().density * value + .5f);
    }

    int surface(int r, int g, int b) {
        return UiPalette.color(activity, Color.rgb(r, g, b));
    }

    LinearLayout vertical() {
        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    static boolean setPlainText(TextView view, String value) {
        if (value.contentEquals(view.getText())) return false;
        view.setText(value);
        return true;
    }

    static void setDescription(View view, String value) {
        CharSequence current = view.getContentDescription();
        if (current == null || !value.contentEquals(current)) view.setContentDescription(value);
    }

    TextView text(String value, int size, int color) {
        TextView view = new TextView(activity);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setPadding(0, dp(7), 0, dp(7));
        view.setTextIsSelectable(true);
        return view;
    }

    PowerLabel powerText(String value, int size, int color) {
        PowerLabel label = new PowerLabel(activity);
        label.setText(value);
        label.setTextSize(size);
        label.setTextColor(color);
        label.setPadding(0, dp(7), 0, dp(7));
        return label;
    }

    EditText field(String hint) {
        return configureField(new EditText(activity), hint);
    }

    <T extends EditText> T configureField(T input, String hint) {
        input.setHint(hint);
        input.setTextColor(foreground);
        input.setHintTextColor(muted);
        input.setTextSize(15);
        input.setSingleLine(true);
        input.setPadding(dp(12), dp(12), dp(12), dp(12));
        input.setBackground(rounded(surface(38, 42, 45), 12));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(8);
        input.setLayoutParams(params);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        return input;
    }

    Button button(String label) {
        Button view = new Button(activity);
        view.setText(label);
        view.setTextColor(background);
        view.setTextSize(14);
        view.setAllCaps(false);
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(accent);
        shape.setCornerRadius(dp(16));
        view.setBackground(pressable(shape, 16, true));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, dp(46));
        params.topMargin = dp(10);
        view.setLayoutParams(params);
        return view;
    }

    Button secondaryButton(String label) {
        Button view = button(label);
        view.setBackground(pressable(rounded(surface(46, 46, 46), 16), 16, false));
        view.setTextColor(foreground);
        return view;
    }

    Drawable pressable(Drawable content, int radius, boolean lightRipple) {
        int rippleColor = lightRipple
            ? (palette.dark ? 0x26000000 : 0x26ffffff)
            : (palette.dark ? 0x24ffffff : 0x1a000000);
        GradientDrawable mask = rounded(Color.WHITE, radius);
        return new RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask);
    }

    GradientDrawable rounded(int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        return shape;
    }

    GradientDrawable cardSurface(int r, int g, int b, int radius) {
        GradientDrawable shape = rounded(surface(r, g, b), radius);
        shape.setStroke(Math.max(1, dp(1)), surface(58, 58, 60));
        return shape;
    }

    Button icon(String name, String description, boolean primary) {
        Button view = new Button(activity);
        view.setText("");
        view.setContentDescription(description);
        view.setMinWidth(0);
        view.setMinimumWidth(0);
        view.setMinHeight(0);
        view.setMinimumHeight(0);
        view.setPadding(dp(12), dp(12), dp(12), dp(12));
        UiIcon image = new UiIcon(name, primary ? background : foreground);
        image.setBounds(0, 0, dp(22), dp(22));
        view.setCompoundDrawables(image, null, null, null);
        view.setBackground(pressable(rounded(primary ? foreground : Color.TRANSPARENT, 24), 24, primary));
        return view;
    }

    LinearLayout toolbar(String title, Runnable back) {
        LinearLayout bar = new LinearLayout(activity);
        bar.setGravity(android.view.Gravity.CENTER_VERTICAL);
        Button close = icon("back", "返回", false);
        bar.addView(close, new LinearLayout.LayoutParams(dp(48), dp(48)));
        close.setOnClickListener(v -> back.run());
        TextView heading = text(title, 20, foreground);
        heading.setTypeface(null, Typeface.BOLD);
        heading.setTextIsSelectable(false);
        bar.addView(heading, new LinearLayout.LayoutParams(0, dp(52), 1));
        return bar;
    }

    Dialog fullscreenDialog() {
        return new Dialog(activity, palette.dark ? R.style.AppTheme : R.style.AppThemeLight);
    }

    AlertDialog showChatDialog(AlertDialog.Builder builder) {
        return showChatDialog(builder.create());
    }

    AlertDialog showChatDialog(AlertDialog dialog) {
        android.view.Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(rounded(palette.dark ? Color.rgb(38, 38, 38) : Color.WHITE, 24));
            window.getDecorView().setClipToOutline(true);
        }
        dialog.show();
        if (window != null) {
            int width = activity.getResources().getDisplayMetrics().widthPixels;
            window.setLayout(Math.min(dp(420), width - dp(48)), WindowManager.LayoutParams.WRAP_CONTENT);
        }
        for (int which : new int[]{AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL}) {
            Button button = dialog.getButton(which);
            if (button == null) continue;
            button.setAllCaps(false);
            button.setMinHeight(dp(42));
            button.setPadding(dp(14), 0, dp(14), 0);
            button.setBackground(pressable(rounded(Color.TRANSPARENT, 12), 12, false));
        }
        return dialog;
    }

    LinearLayout panel(Dialog dialog, String title) {
        return panel(dialog, title, dialog::dismiss);
    }

    LinearLayout panel(Dialog dialog, String title, Runnable back) {
        return panel(dialog, title, back, null);
    }

    LinearLayout panel(Dialog dialog, String title, Runnable back, View accessory) {
        LinearLayout page = vertical();
        page.setPadding(dp(16), dp(16), dp(16), dp(12));
        page.setBackgroundColor(background);
        page.setFitsSystemWindows(true);
        page.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(android.view.WindowInsets.Type.systemBars() | android.view.WindowInsets.Type.ime());
                v.setPadding(dp(16) + bars.left, dp(8) + bars.top, dp(16) + bars.right, dp(12) + bars.bottom);
            }
            return insets;
        });
        LinearLayout bar = toolbar(title, back);
        if (accessory != null) bar.addView(accessory);
        page.addView(bar);
        dialog.setContentView(page);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setStatusBarColor(background);
            dialog.getWindow().setNavigationBarColor(background);
            dialog.getWindow().getDecorView().setSystemUiVisibility(
                palette.dark ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            );
            dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
        return page;
    }

    TextView settingRow(LinearLayout parent, String title, String subtitle, Runnable action) {
        return settingRow(parent, title, subtitle, v -> action.run());
    }

    TextView settingRow(LinearLayout parent, String title, String subtitle, View.OnClickListener action) {
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(8), dp(12), dp(8));
        row.setMinimumHeight(dp(72));
        LinearLayout labels = vertical();
        TextView label = text(title, 16, foreground);
        label.setTextIsSelectable(false);
        labels.addView(label);
        TextView description = text(subtitle, 12, muted);
        description.setTextIsSelectable(false);
        description.setPadding(0, 0, 0, dp(6));
        labels.addView(description);
        row.addView(labels, new LinearLayout.LayoutParams(0, -2, 1));
        ImageView arrow = new ImageView(activity);
        arrow.setImageDrawable(new UiIcon("next", muted));
        row.addView(arrow, new LinearLayout.LayoutParams(dp(20), dp(20)));
        row.setBackground(pressable(cardSurface(31, 31, 31, 14), 14, false));
        LinearLayout.LayoutParams spacing = new LinearLayout.LayoutParams(-1, -2);
        spacing.topMargin = dp(8);
        parent.addView(row, spacing);
        row.setOnClickListener(action);
        return description;
    }

    String error(Exception error) {
        String value = error.getMessage();
        return value == null ? "连接失败，请检查地址、配对信息和网络" : value;
    }

    void toast(String value) {
        Toast.makeText(activity, value, Toast.LENGTH_LONG).show();
    }
}
