package dev.codexlan.remote;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

/** Owns settings, display theme / solar switching, and notification channel dialogs. */
final class SettingsDialogs {
    interface Host {
        RemoteApi api();
        ConnectionController connection();
        AppUpdates appUpdates();
        void onPollNow();
        void onOpenGuide();
        void onOpenNatPierce();
        void onOpenEasyTier();
        void onOpenVoiceModels();
        void onOpenPrompts();
        void onClearPairing();
        void onExportDiagnostics();
    }

    private final Activity activity;
    private final UiKit ui;
    private final Host host;
    private Dialog activeDialog;
    private Handler activeHandler;
    private Runnable activeRefresh;

    SettingsDialogs(Activity activity, UiKit ui, Host host) {
        this.activity = activity;
        this.ui = ui;
        this.host = host;
    }

    void close() {
        if (activeHandler != null && activeRefresh != null) {
            activeHandler.removeCallbacks(activeRefresh);
        }
        activeHandler = null;
        activeRefresh = null;
        if (activeDialog != null && activeDialog.isShowing()) {
            activeDialog.dismiss();
        }
        activeDialog = null;
    }

    void openSettings() {
        close();
        Dialog dialog = ui.fullscreenDialog();
        activeDialog = dialog;
        LinearLayout page = ui.panel(dialog, "设置");
        ScrollView settingsScroll = new ScrollView(activity);
        settingsScroll.setVerticalScrollBarEnabled(false);
        LinearLayout items = ui.vertical();
        settingsScroll.addView(items);
        page.addView(settingsScroll, new LinearLayout.LayoutParams(-1, 0, 1));

        items.addView(ui.text("连接与设备", 13, ui.muted));
        RemoteApi currentApi = host.api();
        ui.settingRow(items, "连接方式", host.connection().networkModeLabel(), v -> {
            if (host.api() == null) dialog.dismiss();
            host.connection().connectionSettingsDialog(v);
        });

        ui.settingRow(items, "当前电脑", currentApi == null ? "尚未配对" : currentApi.address, () ->
            new AlertDialog.Builder(activity)
                .setTitle("电脑连接")
                .setMessage(host.api() == null ? "尚未配对" : host.api().address + "\n\n" + SessionService.message)
                .setPositiveButton("重新同步", (d, w) -> host.onPollNow())
                .setNegativeButton("关闭", null)
                .show()
        );
        TextView networkHint = ui.settingRow(items, "EasyTier 组网", EasyTierVpnService.state, host::onOpenEasyTier);
        ui.settingRow(items, "皎月连", NatPierceVpnService.state + " · 应用内登录与一键连接", host::onOpenNatPierce);
        ui.settingRow(items, "UI 显示模式", displayModeLabel(), this::displaySettings);
        if (currentApi != null) {
            ui.settingRow(items, "Codex-X 提示词", "管理系统指令模板与 AGENTS.md", () -> {
                dialog.dismiss();
                host.onOpenPrompts();
            });
        }
        ui.settingRow(
            items,
            "离线语音模型",
            VoiceModels.ready(activity) ? "中文模型已下载 · 约 42 MB" : "首次使用时下载 · 中文离线识别",
            host::onOpenVoiceModels
        );
        ui.settingRow(items, "通知与后台运行", "任务完成、审批提醒与系统权限", this::notificationSettings);
        ui.settingRow(items, "导出诊断日志", "时间线、同步/任务状态与阶段耗时、卡顿/崩溃堆栈；不含消息正文或凭据", host::onExportDiagnostics);
        if (currentApi != null) {
            ui.settingRow(items, "重新同步", "重新连接电脑并刷新聊天状态", () -> {
                host.onPollNow();
                ui.toast("正在重新同步");
            });
            ui.settingRow(items, "查看连接引导", "预览扫码与配对页面，保留当前连接", () -> {
                dialog.dismiss();
                host.onOpenGuide();
            });
        }

        items.addView(ui.text("关于", 13, ui.muted));
        items.addView(ui.text("Codex LAN · " + appVersion() + "\n非官方远控客户端", 14, ui.muted));
        ui.settingRow(items, "检测更新", "主／次版本提醒、GitHub 下载与电脑插件更新", host.appUpdates()::open);
        if (currentApi != null) {
            ui.settingRow(items, "清除本机配对", "删除本机连接信息，重新配对电脑", () ->
                new AlertDialog.Builder(activity)
                    .setTitle("清除本机配对？")
                    .setMessage("手机上的连接信息将删除。电脑端的授权记录仍需在电脑撤销；EasyTier 配置保留。")
                    .setNegativeButton("返回", null)
                    .setPositiveButton("清除", (d, w) -> {
                        dialog.dismiss();
                        host.onClearPairing();
                    })
                    .show()
            );
        }

        Handler refresh = new Handler(Looper.getMainLooper());
        Runnable networkRefresh = new Runnable() {
            @Override public void run() {
                networkHint.setText(EasyTierVpnService.state);
                if (dialog.isShowing()) refresh.postDelayed(this, 1000);
            }
        };
        activeHandler = refresh;
        activeRefresh = networkRefresh;
        dialog.setOnDismissListener(d -> {
            refresh.removeCallbacks(networkRefresh);
            if (activeDialog == dialog) activeDialog = null;
        });
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawableResource(android.R.color.transparent);
            dialog.getWindow().setLayout(-1, -1);
        }
        refresh.post(networkRefresh);
    }

    private String appVersion() {
        try {
            return activity.getPackageManager().getPackageInfo(activity.getPackageName(), 0).versionName;
        } catch (Exception ignored) {
            return "Preview";
        }
    }

    private SharedPreferences displayPreferences() {
        return activity.getSharedPreferences("display", Context.MODE_PRIVATE);
    }

    private String displayModeLabel() {
        SharedPreferences p = displayPreferences();
        if (p.getBoolean("solar", false)) {
            return "日出日落自动切换 · " + p.getString("city", "所选位置");
        }
        return "light".equals(p.getString("mode", "dark")) ? "明亮模式" : "黑色模式";
    }

    private void displaySettings() {
        SharedPreferences p = displayPreferences();
        Dialog dialog = ui.fullscreenDialog();
        LinearLayout page = ui.panel(dialog, "UI 显示模式");
        ScrollView bodyScroll = new ScrollView(activity);
        LinearLayout body = ui.vertical();
        bodyScroll.addView(body);
        page.addView(bodyScroll, new LinearLayout.LayoutParams(-1, 0, 1));

        body.addView(ui.text("选择适合当前光线的外观", 14, ui.muted));

        LinearLayout modeCard = ui.vertical();
        modeCard.setPadding(ui.dp(12), ui.dp(6), ui.dp(12), ui.dp(6));
        modeCard.setBackground(ui.cardSurface(31, 31, 31, 16));
        RadioGroup modes = new RadioGroup(activity);
        RadioButton dark = new RadioButton(activity);
        RadioButton light = new RadioButton(activity);
        dark.setId(View.generateViewId());
        light.setId(View.generateViewId());
        dark.setText("黑色模式");
        light.setText("明亮模式");
        for (RadioButton item : new RadioButton[]{dark, light}) {
            item.setTextColor(ui.foreground);
            item.setPadding(ui.dp(10), ui.dp(12), ui.dp(10), ui.dp(12));
            modes.addView(item);
        }
        modes.check("light".equals(p.getString("mode", "dark")) ? light.getId() : dark.getId());
        modeCard.addView(modes);
        LinearLayout.LayoutParams cardSpace = new LinearLayout.LayoutParams(-1, -2);
        cardSpace.topMargin = ui.dp(6);
        body.addView(modeCard, cardSpace);

        LinearLayout solarCard = ui.vertical();
        solarCard.setPadding(ui.dp(14), ui.dp(8), ui.dp(14), ui.dp(10));
        solarCard.setBackground(ui.cardSurface(31, 31, 31, 16));
        Switch automatic = new Switch(activity);
        automatic.setText("自动随日出日落改变");
        automatic.setTextColor(ui.foreground);
        automatic.setPadding(0, ui.dp(8), 0, ui.dp(8));
        automatic.setChecked(p.getBoolean("solar", false));
        solarCard.addView(automatic);
        solarCard.addView(ui.text("日出后使用明亮模式，日落后使用黑色模式。按所选城市在本机计算，无需后台定位或联网。关闭自动切换后，恢复上面选择的外观。", 13, ui.muted));
        LinearLayout.LayoutParams solarSpace = new LinearLayout.LayoutParams(-1, -2);
        solarSpace.topMargin = ui.dp(10);
        body.addView(solarCard, solarSpace);

        ui.settingRow(body, "日出日落所在城市", p.getString("city", "尚未选择"), () ->
            chooseThemeCity(() -> {
                dialog.dismiss();
                activity.recreate();
            })
        );

        modes.setOnCheckedChangeListener((group, id) -> {
            p.edit().putString("mode", id == light.getId() ? "light" : "dark").putBoolean("solar", false).apply();
            dialog.dismiss();
            activity.recreate();
        });

        final boolean[] updating = {false};
        automatic.setOnCheckedChangeListener((control, checked) -> {
            if (updating[0]) return;
            if (checked && !p.contains("latitude")) {
                updating[0] = true;
                automatic.setChecked(false);
                updating[0] = false;
                chooseThemeCity(() -> {
                    p.edit().putBoolean("solar", true).apply();
                    dialog.dismiss();
                    activity.recreate();
                });
                return;
            }
            p.edit().putBoolean("solar", checked).apply();
            dialog.dismiss();
            activity.recreate();
        });

        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawableResource(android.R.color.transparent);
            dialog.getWindow().setLayout(-1, -1);
        }
    }

    private void saveThemeCity(String city, double latitude, double longitude, Runnable done) {
        if (!Double.isFinite(latitude) || !Double.isFinite(longitude) || Math.abs(latitude) > 90 || Math.abs(longitude) > 180) {
            ui.toast("纬度范围 -90～90，经度范围 -180～180");
            return;
        }
        displayPreferences().edit()
            .putString("city", city)
            .putLong("latitude", Double.doubleToLongBits(latitude))
            .putLong("longitude", Double.doubleToLongBits(longitude))
            .apply();
        done.run();
    }

    private void chooseThemeCity(Runnable done) {
        String[] cities = {"北京", "上海", "广州", "深圳", "成都", "杭州", "武汉", "西安", "乌鲁木齐", "自定义经纬度"};
        double[][] points = {
            {39.90, 116.40}, {31.23, 121.47}, {23.13, 113.26},
            {22.54, 114.06}, {30.57, 104.07}, {30.27, 120.15},
            {30.59, 114.31}, {34.34, 108.94}, {43.83, 87.62}
        };
        new AlertDialog.Builder(activity)
            .setTitle("日出日落所在城市")
            .setItems(cities, (d, index) -> {
                if (index < points.length) {
                    saveThemeCity(cities[index], points[index][0], points[index][1], done);
                    return;
                }
                LinearLayout form = ui.vertical();
                form.setPadding(ui.dp(20), ui.dp(4), ui.dp(20), ui.dp(8));
                EditText name = ui.field("城市名称");
                EditText lat = ui.field("纬度，例如 31.23");
                EditText lon = ui.field("经度，例如 121.47");
                int type = InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL | InputType.TYPE_NUMBER_FLAG_SIGNED;
                lat.setInputType(type);
                lon.setInputType(type);
                form.addView(name);
                form.addView(lat);
                form.addView(lon);

                AlertDialog custom = new AlertDialog.Builder(activity)
                    .setTitle("自定义位置")
                    .setView(form)
                    .setNegativeButton("取消", null)
                    .setPositiveButton("保存", null)
                    .create();
                custom.setOnShowListener(v -> custom.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(button -> {
                    try {
                        double latitude = Double.parseDouble(lat.getText().toString());
                        double longitude = Double.parseDouble(lon.getText().toString());
                        if (Math.abs(latitude) > 90 || Math.abs(longitude) > 180) throw new Exception();
                        String cityName = name.getText().toString().trim();
                        saveThemeCity(cityName.isEmpty() ? "自定义位置" : cityName, latitude, longitude, () -> {
                            custom.dismiss();
                            done.run();
                        });
                    } catch (Exception error) {
                        ui.toast("请输入有效的经纬度");
                    }
                }));
                custom.show();
            })
            .show();
    }

    private void notificationSettings() {
        new AlertDialog.Builder(activity)
            .setTitle("通知与后台同步")
            .setItems(
                new String[]{
                    "隐藏后台同步运行提示",
                    "隐藏 EasyTier 运行提示",
                    "任务完成：横幅/锁屏提醒",
                    "需要审批：横幅/锁屏提醒",
                    "全部通知类别与权限",
                    "HyperOS 后台/省电设置"
                },
                (dialog, which) -> {
                    if (which < 2) {
                        String channel = which == 0 ? "chat_connection" : "easytier";
                        new AlertDialog.Builder(activity)
                            .setTitle("隐藏运行提示")
                            .setMessage("在下一页关闭此通知类别即可隐藏常驻提示。请保留应用总通知权限，以及“连接成功”“需要审批”“任务完成或失败”类别。Android 系统自己的 VPN/活动应用标识仍由系统管理。")
                            .setPositiveButton("打开此类别", (details, button) -> openNotificationChannel(channel))
                            .setNegativeButton("返回", null)
                            .show();
                    } else if (which == 2 || which == 3) {
                        String channel = which == 2 ? ChatNotifications.resultChannel(activity) : "chat_approval";
                        new AlertDialog.Builder(activity)
                            .setTitle("开启横幅与锁屏提醒")
                            .setMessage("请在下一页启用通知、悬浮通知/横幅、锁屏通知，并选择提醒而非静默。若类别页面没有这些选项，请到应用通知设置开启“Codex LAN”的悬浮通知和锁屏通知；勿扰模式也可能抑制提示。锁屏息屏时不会显示亮屏顶部横幅，是否亮屏由系统通知设置决定。")
                            .setPositiveButton("打开此类别", (details, button) -> openNotificationChannel(channel))
                            .setNeutralButton("应用通知设置", (details, button) -> openAppNotificationSettings())
                            .setNegativeButton("返回", null)
                            .show();
                    } else if (which == 4) {
                        openAppNotificationSettings();
                    } else {
                        try {
                            activity.startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                        } catch (ActivityNotFoundException ignored) {
                            ui.toast("请在系统设置 → 省电策略中设为“无限制”");
                        }
                    }
                }
            )
            .setNegativeButton("返回", null)
            .show();
    }

    private void openAppNotificationSettings() {
        try {
            activity.startActivity(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, activity.getPackageName()));
        } catch (ActivityNotFoundException ignored) {
            try {
                activity.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + activity.getPackageName())));
            } catch (Exception unavailable) {
                ui.toast("请在系统设置 → 应用中打开通知权限");
            }
        }
    }

    private void openNotificationChannel(String channel) {
        try {
            activity.startActivity(new Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, activity.getPackageName())
                .putExtra(Settings.EXTRA_CHANNEL_ID, channel));
        } catch (ActivityNotFoundException unavailable) {
            openAppNotificationSettings();
        }
    }
}
