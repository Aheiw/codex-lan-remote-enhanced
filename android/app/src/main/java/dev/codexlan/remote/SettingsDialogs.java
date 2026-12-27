package dev.codexlan.remote;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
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
        void onComposerSettingsChanged();
        void onOpenPrompts();
        void onClearPairing();
        void onExportDiagnostics();
    }

    private final Activity activity;
    private final UiKit ui;
    private final Host host;
    private Dialog activeDialog;
    private Dialog detailDialog;
    private Runnable refreshDetail;
    private TextView connectionLabel;
    private TextView syncLabel;
    private boolean checkingSync;
    private boolean reloading;

    SettingsDialogs(Activity activity, UiKit ui, Host host) {
        this.activity = activity;
        this.ui = ui;
        this.host = host;
    }

    void close() {
        if (detailDialog != null) detailDialog.dismiss();
        detailDialog = null;
        refreshDetail = null;
        connectionLabel = null;
        syncLabel = null;
        if (activeDialog != null && activeDialog.isShowing()) {
            activeDialog.dismiss();
        }
        activeDialog = null;
    }

    void refresh() {
        if (connectionLabel != null) connectionLabel.setText(connectionSummary());
        if (syncLabel != null && !checkingSync) syncLabel.setText(LiveSyncBridge.summary());
        if (refreshDetail != null && detailDialog != null && detailDialog.isShowing()) refreshDetail.run();
    }

    private String connectionSummary() {
        return host.api() == null ? "尚未配对" : host.connection().networkModeLabel().replace("  ›", "");
    }

    private void section(LinearLayout items, String title) {
        TextView label = ui.text(title, 13, ui.muted);
        label.setTextIsSelectable(false);
        label.setPadding(ui.dp(4), ui.dp(items.getChildCount() == 0 ? 8 : 20), 0, 0);
        items.addView(label);
    }

    private LinearLayout page(Dialog dialog, String title) {
        LinearLayout page = ui.panel(dialog, title);
        ScrollView scroll = new ScrollView(activity);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout items = ui.vertical();
        scroll.addView(items);
        page.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        return items;
    }

    private void showDetail(String title, java.util.function.Consumer<LinearLayout> populate) {
        if (detailDialog != null && detailDialog.isShowing()) return;
        Dialog dialog = ui.fullscreenDialog();
        detailDialog = dialog;
        LinearLayout items = page(dialog, title);
        refreshDetail = () -> {
            items.removeAllViews();
            populate.accept(items);
        };
        refreshDetail.run();
        dialog.setOnDismissListener(d -> {
            if (detailDialog != dialog) return;
            detailDialog = null;
            refreshDetail = null;
            refresh();
        });
        dialog.show();
    }

    void openSettings() {
        close();
        Dialog dialog = ui.fullscreenDialog();
        activeDialog = dialog;
        LinearLayout items = page(dialog, "设置");
        section(items, "常用");
        connectionLabel = ui.settingRow(items, "连接", connectionSummary(), () -> showDetail("连接", this::connections));
        ui.settingRow(items, "连接质量", "同步状态、操作时延、传输速度和重连原因",
            () -> showDetail("连接质量", this::connectionQuality));
        ui.settingRow(items, "通知与后台运行", "消息提醒、系统权限与省电设置",
            () -> showDetail("通知与后台运行", this::notificationSettings));
        ui.settingRow(items, "外观", displayModeLabel(), this::displaySettings);
        section(items, "聊天");
        SharedPreferences prefs = activity.getPreferences(Context.MODE_PRIVATE);
        String[] modes = {"立即插话", "排队发送"};
        TextView[] modeLabel = new TextView[1];
        modeLabel[0] = ui.settingRow(items, "发送方式",
            modes["queue".equals(prefs.getString("chatSendMode", "steer")) ? 1 : 0], () ->
            ui.showChatDialog(new AlertDialog.Builder(activity).setTitle("发送方式")
                .setSingleChoiceItems(modes, "queue".equals(prefs.getString("chatSendMode", "steer")) ? 1 : 0,
                    (choice, index) -> {
                        prefs.edit().putString("chatSendMode", index == 1 ? "queue" : "steer").apply();
                        modeLabel[0].setText(modes[index]);
                        host.onComposerSettingsChanged();
                        choice.dismiss();
                    })));
        Switch voice = new Switch(activity);
        voice.setText("语音输入");
        voice.setTextColor(ui.foreground);
        voice.setPadding(ui.dp(12),0,ui.dp(12),0);
        voice.setChecked(prefs.getBoolean("voiceEnabled", VoiceModels.ready(activity)));
        voice.setOnCheckedChangeListener((button, checked) -> {
            prefs.edit().putBoolean("voiceEnabled",checked).apply();
            host.onComposerSettingsChanged();
            if (checked && !VoiceModels.ready(activity)) host.onOpenVoiceModels();
        });
        items.addView(voice,new LinearLayout.LayoutParams(-1,ui.dp(52)));
        if (host.api() != null) {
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
        section(items, "关于与支持");
        ui.settingRow(items,"传输任务","正在传输和最近的文件",()->TransferActions.list(activity));
        ui.settingRow(items,"清理预览缓存","保留草稿和未完成的下载",()->{
            java.io.File[] files=new java.io.File(activity.getCacheDir(),"previews").listFiles();
            int count=0;
            if(files!=null)for(java.io.File file:files)if(file.isFile()&&!file.getName().endsWith(".tmp")&&file.delete())count++;
            ui.toast("已清理 "+count+" 个缓存文件");
        });
        syncLabel=ui.settingRow(items,"检测 Obsidian 同步通道",checkingSync?"正在检测…":LiveSyncBridge.summary(),this::checkSync);
        ui.settingRow(items, "分享诊断日志", "分享、保存文件或复制摘要", host::onExportDiagnostics);
        ui.settingRow(items, "检测更新", "Codex LAN · " + appVersion(), host.appUpdates()::open);
        dialog.setOnDismissListener(d -> {
            if (activeDialog == dialog) {
                host.onComposerSettingsChanged();
                activeDialog = null;
                connectionLabel = null;
                syncLabel = null;
            }
        });
        dialog.show();
    }

    private void connectionQuality(LinearLayout items) {
        SessionService.ConnectionPhase phase = SessionService.phase;
        ConnectionQuality.Snapshot quality = Diagnostics.connectionQuality(phase == SessionService.ConnectionPhase.CONNECTED);
        LinearLayout header = new LinearLayout(activity);
        header.setGravity(android.view.Gravity.CENTER_VERTICAL);
        String time = java.text.DateFormat.getTimeInstance(java.text.DateFormat.MEDIUM).format(new java.util.Date());
        TextView stamp = ui.text("本机快照 · " + time, 14, ui.muted);
        stamp.setTextIsSelectable(false);
        header.addView(stamp, new LinearLayout.LayoutParams(0, -2, 1));
        View refresh = ui.icon("reset", "刷新本机快照", false);
        refresh.setTooltipText(refresh.getContentDescription());
        refresh.setOnClickListener(v -> {
            if (refreshDetail != null) refreshDetail.run();
        });
        header.addView(refresh, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
        items.addView(header);

        String stage = switch (phase) {
            case IDLE -> "同步服务未运行";
            case PAUSED -> "已暂停";
            case WAITING -> "等待连接";
            case ERROR -> "连接异常";
            default -> quality.sync();
        };
        qualityRow(items, "连接方式", quality.mode());
        qualityRow(items, "网络 RTT", quality.rtt());
        qualityRow(items, "同步阶段", stage);
        qualityRow(items, "上次响应", quality.signal());
        qualityRow(items, "上次更新", quality.frame());

        section(items, "操作时延 · 上次成功请求，含电脑处理时间");
        qualityRow(items, "发送指令", quality.command());
        qualityRow(items, "选择聊天", quality.select());
        qualityRow(items, "新建聊天", quality.create());

        section(items, "文件吞吐 · 上次成功传输的新增字节 / 总耗时");
        qualityRow(items, "上传", quality.upload());
        qualityRow(items, "下载", quality.download());

        section(items, "同步恢复");
        qualityRow(items, "最近重连原因", quality.reconnect());
        qualityRow(items, "最近同步异常", quality.failure());
    }

    private void qualityRow(LinearLayout items, String title, String value) {
        LinearLayout row = new LinearLayout(activity);
        row.setPadding(ui.dp(4), 0, ui.dp(4), 0);
        TextView label = ui.text(title, 14, ui.muted);
        label.setTextIsSelectable(false);
        row.addView(label, new LinearLayout.LayoutParams(0, -2, 1));
        TextView result = ui.text(value, 15, ui.foreground);
        result.setGravity(android.view.Gravity.END);
        row.addView(result, new LinearLayout.LayoutParams(0, -2, 2));
        items.addView(row);
    }

    private void checkSync(){
        if(checkingSync)return;
        checkingSync=true;
        syncLabel.setText("正在检测…");
        java.util.concurrent.CompletableFuture.supplyAsync(LiveSyncBridge::checkChannel)
            .whenComplete((result,error)->activity.runOnUiThread(()->{
                checkingSync=false;
                if(syncLabel==null||activity.isDestroyed()||activity.isFinishing())return;
                syncLabel.setText(LiveSyncBridge.summary());
                new AlertDialog.Builder(activity).setTitle("Obsidian 同步通道")
                    .setMessage((error==null?result:"检测失败")+"\n\nLiveSync 本机地址\nhttp://127.0.0.1:15984")
                    .setPositiveButton("知道了",null)
                    .setNeutralButton("诊断日志",(d,w)->host.onExportDiagnostics()).show();
            }));
    }

    private void reload(RemoteApi current) {
        if(reloading)return;
        new AlertDialog.Builder(activity).setTitle("重载 Codex++ 扩展？")
            .setMessage("将刷新电脑上的 Codex 页面，重新加载已启用的扩展。连接会短暂中断，电脑上未保存的输入可能丢失。")
            .setNegativeButton("取消",null)
            .setPositiveButton("刷新并重载",(dialog,which)->{
                if(reloading||current!=host.api())return;
                reloading=true;
                refresh();
                RemoteApi channel=current.readChannel();
                java.util.concurrent.CompletableFuture.supplyAsync(()->{
                    try{
                        return channel.call("POST","/v1/desktop/reload",TaskPanel.fields("confirm",true),
                            java.util.UUID.randomUUID().toString()).optBoolean("reloaded") ? "" : "电脑未确认重载";
                    }catch(RemoteApi.ApiException e){
                        return e.status==404?"请先升级电脑插件":e.getMessage();
                    }catch(Exception e){
                        return "未收到重载回执，请检查电脑连接";
                    }finally{channel.cancel();}
                }).whenComplete((message,error)->activity.runOnUiThread(()->{
                    reloading=false;
                    boolean ok=error==null&&"".equals(message);
                    Diagnostics.recordEvent(ok?"desktop.reload.ready":"desktop.reload.unconfirmed");
                    if(activity.isDestroyed()||activity.isFinishing()||current!=host.api())return;
                    refresh();
                    ui.toast(ok?"电脑页面已重载，兼容桥已就绪":message==null?"重载未确认":message);
                    if(ok)host.onPollNow();
                }));
            }).show();
    }

    private void connections(LinearLayout items) {
        RemoteApi currentApi = host.api();
        section(items, "连接方式");
        ui.settingRow(items, "局域网直连", "同一网络 · 搜索电脑或填写地址", () -> {
            if (currentApi == null) close();
            host.connection().showLanComputers();
        });
        ui.settingRow(items, "皎月连", NatPierceVpnService.state, host::onOpenNatPierce);
        ui.settingRow(items, "EasyTier", EasyTierVpnService.state, host::onOpenEasyTier);
        section(items, "电脑与配对");
        if (currentApi != null) {
            ui.settingRow(items, "当前电脑 · " + connectionSummary(), currentApi.address + "\n" + SessionService.message,
                host.connection()::connectionSettingsDialog);
            ui.settingRow(items, "重新同步", "重新连接电脑并刷新聊天状态", () -> {
                host.onPollNow();
                ui.toast("正在重新同步");
            });
            ui.settingRow(items,"重载 Codex++ 扩展",reloading?"正在等待电脑页面重新就绪…":"刷新电脑页面，重新加载扩展",()->reload(currentApi));
        }
        ui.settingRow(items, "连接引导", "扫码或手动配对电脑", () -> {
            close();
            host.onOpenGuide();
        });
        if (currentApi != null) {
            ui.settingRow(items, "清除本机配对", "删除本机连接信息，重新配对电脑", () ->
                new AlertDialog.Builder(activity)
                    .setTitle("清除本机配对？")
                    .setMessage("手机上的连接信息将删除。电脑端的授权记录仍需在电脑撤销；EasyTier 配置保留。")
                    .setNegativeButton("返回", null)
                    .setPositiveButton("清除", (d, w) -> {
                        close();
                        host.onClearPairing();
                    })
                    .show()
            );
        }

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
        return "light".equals(p.getString("mode", "light")) ? "明亮模式" : "黑色模式";
    }

    private void displaySettings() {
        SharedPreferences p = displayPreferences();
        Dialog dialog = ui.fullscreenDialog();
        LinearLayout page = ui.panel(dialog, "外观");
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
        modes.check("light".equals(p.getString("mode", "light")) ? light.getId() : dark.getId());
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

    private void notificationSettings(LinearLayout items) {
        NotificationManager manager = activity.getSystemService(NotificationManager.class);
        ChatNotifications.ensureChannels(activity);
        String result = ChatNotifications.resultChannel(activity);
        boolean appEnabled = manager.areNotificationsEnabled();
        ui.settingRow(items, "系统通知权限", appEnabled ? "已开启" : "已关闭，所有提醒均无法显示", this::openAppNotificationSettings);
        section(items, "消息提醒");
        for (NotificationPresentation.Reminder reminder : NotificationPresentation.Reminder.values()) {
            String id = reminder.channel(result);
            NotificationChannel channel = manager.getNotificationChannel(id);
            boolean blocked = channel != null && channel.getImportance() == NotificationManager.IMPORTANCE_NONE;
            Switch toggle = new Switch(activity);
            toggle.setText(reminder.title);
            toggle.setTextColor(ui.foreground);
            toggle.setTextSize(16);
            toggle.setPadding(ui.dp(14), ui.dp(10), ui.dp(14), ui.dp(10));
            toggle.setMinHeight(ui.dp(56));
            toggle.setBackground(ui.pressable(ui.cardSurface(31, 31, 31, 14), 14, false));
            toggle.setChecked(ChatNotifications.enabled(activity, reminder));
            toggle.setOnCheckedChangeListener((button, checked) -> {
                ChatNotifications.setEnabled(activity, reminder, checked);
                if (checked && !appEnabled) openAppNotificationSettings();
                else if (checked && blocked) openNotificationChannel(id);
            });
            LinearLayout.LayoutParams spacing = new LinearLayout.LayoutParams(-1, -2);
            spacing.topMargin = ui.dp(8);
            items.addView(toggle, spacing);
        }
        section(items, "系统通知类别与声音");
        for (NotificationPresentation.ChannelSpec spec : NotificationPresentation.channels(result)) {
            NotificationChannel channel = manager.getNotificationChannel(spec.id);
            if (channel == null) continue;
            ui.settingRow(items, spec.title, NotificationPresentation.channelStatus(appEnabled, channel),
                () -> {
                    if (appEnabled) openNotificationChannel(spec.id);
                    else openAppNotificationSettings();
                });
        }
        section(items, "后台运行");
        ui.settingRow(items, "电池优化", "系统省电设置", () -> {
            try {
                activity.startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (ActivityNotFoundException ignored) {
                ui.toast("请在系统设置 → 省电策略中设为“无限制”");
            }
        });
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
