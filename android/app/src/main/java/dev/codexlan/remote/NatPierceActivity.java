package dev.codexlan.remote;

import android.app.Activity;
import android.content.*;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.VpnService;
import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.widget.*;
import org.json.JSONObject;
import java.util.Collections;
import java.util.List;

/** First-party connection UI; the official app's activities are never launched. */
public final class NatPierceActivity extends Activity {
    private UiPalette palette;
    private UiKit ui;
    private LinearLayout page, computers, advancedBody;
    private EditText user, password, port, code, accessPassword;
    private TextView status, targetLabel, advancedToggle;
    private Button login, refresh, manual, connect, disconnect, logout;
    private JSONObject config = new JSONObject();
    private List<NatPierceProtocol.Computer> computerRows = Collections.emptyList();
    private boolean busy, visible, openWhenReady, advancedOpen;
    private boolean awaitingStart;
    private boolean resumeVerifiedSync;
    private String activeAction = "", feedback = "";
    private final BroadcastReceiver updates = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) { renderStatus(); }
    };

    @Override public void onCreate(Bundle state) {
        palette = UiPalette.of(this);
        setTheme(palette.dark ? R.style.AppTheme : R.style.AppThemeLight);
        super.onCreate(state);
        ui = new UiKit(this, palette);
        getWindow().setStatusBarColor(palette.background);
        getWindow().setNavigationBarColor(palette.background);
        getWindow().getDecorView().setSystemUiVisibility(
            palette.dark ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        );
        if (state != null) {
            openWhenReady = state.getBoolean("openWhenReady");
            advancedOpen = state.getBoolean("advancedOpen");
            resumeVerifiedSync = state.getBoolean("resumeVerifiedSync");
        }
        try {
            JSONObject saved = new SecureSession(this, "natpierce").load();
            if (saved != null) config = saved;
        } catch (Exception failure) {
            feedback = "无法读取加密账号，请重新登录";
        }

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(palette.background);
        page = ui.vertical();
        page.setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(24));
        page.setBackgroundColor(palette.background);
        scroll.addView(page);
        setContentView(scroll);
        page.setOnApplyWindowInsetsListener((view, insets) -> {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(
                    android.view.WindowInsets.Type.systemBars() | android.view.WindowInsets.Type.ime()
                );
                view.setPadding(ui.dp(16) + bars.left, ui.dp(10) + bars.top, ui.dp(16) + bars.right, ui.dp(20) + bars.bottom);
            }
            return insets;
        });

        page.addView(ui.toolbar("皎月连", this::finish));
        page.addView(ui.text("在这里登录并连接电脑，接通后直接进入聊天，无需打开官方客户端。", 13, palette.muted));

        // Primary control and live status sit at the top so they stay visible without scrolling.
        LinearLayout connectCard = card("当前连接");
        targetLabel = ui.text("", 15, palette.foreground);
        targetLabel.setTypeface(null, android.graphics.Typeface.BOLD);
        targetLabel.setPadding(0, ui.dp(4), 0, ui.dp(4));
        connectCard.addView(targetLabel);

        status = ui.text("", 13, palette.accent);
        status.setPadding(0, 0, 0, ui.dp(8));
        connectCard.addView(status);

        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        connect = ui.button("一键连接并进入聊天");
        LinearLayout.LayoutParams connectParams = new LinearLayout.LayoutParams(0, -2, 2f);
        actionRow.addView(connect, connectParams);
        disconnect = ui.secondaryButton("断开");
        LinearLayout.LayoutParams disconnectParams = new LinearLayout.LayoutParams(0, -2, 1f);
        disconnectParams.leftMargin = ui.dp(8);
        actionRow.addView(disconnect, disconnectParams);
        connectCard.addView(actionRow);

        connect.setOnClickListener(v -> connect());
        disconnect.setOnClickListener(v -> {
            openWhenReady = false;
            NetworkSettings.pauseVpn(this, "natpierce");
            NatPierceVpnService.disconnect(this);
            feedback = "已断开内置皎月连";
            ui.toast(feedback);
            renderStatus();
        });

        LinearLayout accountCard = card("账号与电脑列表");
        user = field(accountCard, "皎月连账号", false);
        user.setText(config.optString("username"));
        password = field(accountCard, "皎月连密码", true);
        password.setText(config.optString("password"));

        LinearLayout accountActions = new LinearLayout(this);
        accountActions.setOrientation(LinearLayout.HORIZONTAL);
        login = ui.button("登录账号");
        LinearLayout.LayoutParams loginParams = new LinearLayout.LayoutParams(0, -2, 1f);
        accountActions.addView(login, loginParams);
        refresh = ui.secondaryButton("刷新电脑");
        LinearLayout.LayoutParams refreshParams = new LinearLayout.LayoutParams(0, -2, 1f);
        refreshParams.leftMargin = ui.dp(8);
        accountActions.addView(refresh, refreshParams);
        LinearLayout.LayoutParams actionsSpace = new LinearLayout.LayoutParams(-1, -2);
        actionsSpace.topMargin = ui.dp(6);
        accountCard.addView(accountActions, actionsSpace);

        login.setOnClickListener(v -> login());
        refresh.setOnClickListener(v -> refresh());

        computers = ui.vertical();
        LinearLayout.LayoutParams listSpace = new LinearLayout.LayoutParams(-1, -2);
        listSpace.topMargin = ui.dp(8);
        accountCard.addView(computers, listSpace);

        LinearLayout advancedCard = card(null);
        advancedToggle = ui.text("", 14, palette.foreground);
        advancedToggle.setTypeface(null, android.graphics.Typeface.BOLD);
        advancedToggle.setTextIsSelectable(false);
        advancedToggle.setPadding(0, ui.dp(4), 0, ui.dp(4));
        advancedCard.addView(advancedToggle);
        advancedBody = ui.vertical();
        advancedCard.addView(advancedBody);
        advancedToggle.setOnClickListener(v -> {
            advancedOpen = !advancedOpen;
            updateAdvancedVisibility();
        });

        code = field(advancedBody, "电脑识别码（可选手动输入）", false);
        accessPassword = field(advancedBody, "电脑访问密码（没有则留空）", true);
        manual = ui.secondaryButton("使用此识别码");
        advancedBody.addView(manual);
        manual.setOnClickListener(v -> {
            if (busy || NatPierceVpnService.running) {
                ui.toast(NatPierceVpnService.running ? "请先断开当前连接再切换电脑" : "正在处理中，请稍候");
                return;
            }
            String value = code.getText().toString().trim();
            if (value.isEmpty() || value.contains("|") || value.length() > 128) {
                feedback = "请输入有效的电脑识别码";
                ui.toast(feedback);
                renderStatus();
                return;
            }
            choose(value, value, accessPassword.getText().toString(), false);
        });
        port = field(advancedBody, "电脑插件端口（默认 9443）", false);
        port.setInputType(InputType.TYPE_CLASS_NUMBER);
        port.setText(String.valueOf(config.optInt("port", 9443)));

        logout = ui.secondaryButton("退出账号并清除本机皎月连信息");
        LinearLayout.LayoutParams logoutSpace = new LinearLayout.LayoutParams(-1, -2);
        logoutSpace.topMargin = ui.dp(6);
        advancedBody.addView(logout, logoutSpace);
        logout.setOnClickListener(v -> {
            if (busy || NatPierceVpnService.running) {
                feedback = "请先断开内置皎月连后再退出账号";
                ui.toast(feedback);
                renderStatus();
                return;
            }
            busy = true;
            activeAction = "logout";
            renderStatus();
            NatPierceCore.WORK.execute(() -> {
                try {
                    if (!NatPierceVpnService.running) {
                        NatPierceCore.logoutLoaded();
                        NetworkSettings.pauseVpn(this, "natpierce");
                        new SecureSession(this, "natpierce").clear();
                        ui(() -> {
                            config = new JSONObject();
                            computerRows = Collections.emptyList();
                            user.setText("");
                            password.setText("");
                            accessPassword.setText("");
                            code.setText("");
                            showComputers(computerRows);
                            feedback = "已退出并清除皎月连账号";
                            ui.toast(feedback);
                        });
                    }
                } catch (Exception failure) {
                    progress(message(failure), true);
                } finally {
                    ui(() -> { busy = false; activeAction = ""; renderStatus(); });
                }
            });
        });

        LinearLayout helpCard = card("使用说明");
        helpCard.addView(ui.text("内置官方内核 v" + NatPierceCore.VERSION + "；电脑端需运行皎月连并开启“虚拟组网”，同时开启 Codex LAN 的“组网免扫码连接”（已有配对继续校验原证书）。", 12, palette.muted));
        helpCard.addView(ui.text("Android 同时只能运行一个 VPN，连接时系统会切换为 Codex LAN 组网隧道。", 12, palette.muted));

        updateAdvancedVisibility();
        renderStatus();
    }

    private LinearLayout card(String title) {
        LinearLayout box = ui.vertical();
        box.setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(14));
        box.setBackground(ui.cardSurface(28, 28, 28, 18));
        LinearLayout.LayoutParams space = new LinearLayout.LayoutParams(-1, -2);
        space.topMargin = ui.dp(10);
        page.addView(box, space);
        if (title != null && !title.isEmpty()) {
            TextView heading = ui.text(title, 14, palette.foreground);
            heading.setTypeface(null, android.graphics.Typeface.BOLD);
            heading.setTextIsSelectable(false);
            box.addView(heading);
        }
        return box;
    }

    private void updateAdvancedVisibility() {
        if (advancedToggle != null) {
            advancedToggle.setText((advancedOpen ? "⌄  " : "›  ") + "手动输入识别码、端口与账号管理");
        }
        if (advancedBody != null) {
            advancedBody.setVisibility(advancedOpen ? View.VISIBLE : View.GONE);
        }
    }

    private EditText field(LinearLayout parent, String hint, boolean secret) {
        EditText input = ui.field(hint);
        input.setInputType(InputType.TYPE_CLASS_TEXT | (secret ? InputType.TYPE_TEXT_VARIATION_PASSWORD : InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS));
        input.setSaveEnabled(false);
        parent.addView(input);
        return input;
    }

    private void ui(Runnable action) {
        runOnUiThread(() -> { if (!isDestroyed() && !isFinishing()) action.run(); });
    }

    private void progress(String value, boolean toast) {
        ui(() -> {
            feedback = value;
            if (toast && value != null && !value.isEmpty()) ui.toast(value);
            renderStatus();
        });
    }

    private static String message(Exception error) {
        return error.getMessage() == null ? "连接失败，请重试" : error.getMessage();
    }

    private JSONObject credentials() throws Exception {
        return NatPierceProfile.credentials(config, user.getText().toString(), password.getText().toString());
    }

    private void login() {
        if (busy || NatPierceVpnService.running) {
            ui.toast(NatPierceVpnService.running ? "请先断开当前连接再切换账号" : "正在处理中，请稍候");
            return;
        }
        final JSONObject next;
        try { next = credentials(); }
        catch (Exception failure) { progress(message(failure), true); return; }
        busy = true;
        activeAction = "login";
        feedback = "正在登录皎月连并获取电脑列表…";
        renderStatus();
        NatPierceCore.WORK.execute(() -> {
            try {
                if (NatPierceVpnService.running) throw new Exception("请先断开组网再切换账号");
                NatPierceCore core = NatPierceCore.load(this, text -> progress(text, false));
                core.login(this, next, true);
                List<NatPierceProtocol.Computer> rows = NatPierceProtocol.computers(core.text("pClist"));
                ui(() -> {
                    config = next;
                    computerRows = rows;
                    if (config.optString("target").isEmpty() && !config.has("verifiedTarget") && rows.size() == 1) {
                        NatPierceProtocol.Computer only = rows.get(0);
                        try {
                            config.put("target", only.id()).put("targetName", only.name()).put("targetPassword", "").put("shortId", only.id().length() < 8);
                            new SecureSession(this, "natpierce").save(config);
                        } catch (Exception ignored) {}
                    }
                    showComputers(rows);
                    feedback = listFeedback(rows);
                    ui.toast(feedback);
                });
            } catch (Exception failure) {
                progress(message(failure), true);
            } finally {
                ui(() -> { busy = false; activeAction = ""; renderStatus(); });
            }
        });
    }

    private void refresh() {
        if (busy || NatPierceVpnService.running) {
            ui.toast(NatPierceVpnService.running ? "请先断开当前连接再刷新列表" : "正在处理中，请稍候");
            return;
        }
        final JSONObject next;
        try { next = credentials(); }
        catch (Exception failure) { progress(message(failure), true); return; }
        busy = true;
        activeAction = "refresh";
        feedback = "正在刷新电脑列表…";
        renderStatus();
        NatPierceCore.WORK.execute(() -> {
            try {
                if (NatPierceVpnService.running) throw new Exception("请先断开组网");
                NatPierceCore core = NatPierceCore.load(this, text -> progress(text, false));
                core.login(this, next, true);
                List<NatPierceProtocol.Computer> rows = NatPierceProtocol.computers(core.text("pClist"));
                ui(() -> {
                    config = next;
                    computerRows = rows;
                    showComputers(rows);
                    feedback = listFeedback(rows);
                    ui.toast(feedback);
                });
            } catch (Exception failure) {
                progress(message(failure), true);
            } finally {
                ui(() -> { busy = false; activeAction = ""; renderStatus(); });
            }
        });
    }

    private String listFeedback(List<NatPierceProtocol.Computer> rows) {
        if (rows.isEmpty()) return "暂无在线电脑，请检查电脑端皎月连或手动输入识别码";
        if (NatPierceProfile.namedShortTarget(config) && NatPierceProfile.listedTarget(config, rows) == null) {
            return "所选电脑已离线或存在重名，请核对电脑名称和识别码";
        }
        return "找到 " + rows.size() + " 台在线电脑" + (config.optString("target").isEmpty() ? "，请选择运行 Codex LAN 的电脑" : "");
    }

    private void showComputers(List<NatPierceProtocol.Computer> rows) {
        computers.removeAllViews();
        if (rows.isEmpty()) return;
        NatPierceProtocol.Computer selectedRow = NatPierceProfile.listedTarget(config, rows);
        NatPierceProtocol.Computer verifiedRow = NatPierceProfile.listedTarget(config.optJSONObject("verifiedTarget"), rows);
        for (NatPierceProtocol.Computer row : rows) {
            boolean selected = row == selectedRow;
            String previous = row == verifiedRow ? " · 上次验证通过" : "";
            Button button = ui.secondaryButton((selected ? "✓ 已选 · " : "") + row.name() + " · " + row.id() + previous);
            if (selected) {
                GradientDrawable bg = ui.rounded(palette.dark ? Color.argb(46, 52, 199, 89) : Color.argb(32, 33, 122, 74), 14);
                bg.setStroke(Math.max(2, ui.dp(1)), palette.accent);
                button.setBackground(ui.pressable(bg, 14, false));
                button.setTextColor(palette.accent);
            }
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
            params.topMargin = ui.dp(6);
            computers.addView(button, params);
            button.setOnClickListener(v -> {
                if (busy || NatPierceVpnService.running) {
                    ui.toast(NatPierceVpnService.running ? "请先断开当前连接再切换电脑" : "正在处理中，请稍候");
                    return;
                }
                choose(row.id(), row.name(), "", row.id().length() < 8);
            });
        }
    }

    private void choose(String id, String name, String secret, boolean shortId) {
        try {
            config = credentials();
            config.put("target", id).put("targetName", name).put("targetPassword", secret).put("shortId", shortId);
            new SecureSession(this, "natpierce").save(config);
            feedback = "已选择电脑：" + name + "，可直接点击上方“一键连接”";
            showComputers(computerRows);
            ui.toast("已选择：" + name);
            renderStatus();
        } catch (Exception failure) {
            progress("无法选择电脑，请先输入账号和密码", true);
        }
    }

    private void connect() {
        if (busy) return;
        if (NatPierceVpnService.running) {
            if (NatPierceVpnService.ready) openChat();
            else if (!NatPierceVpnService.connecting) { openWhenReady = true; feedback = ""; startConnection(); }
            else {
                feedback = "正在验证电脑聊天服务，请稍候";
                ui.toast(feedback);
                renderStatus();
            }
            return;
        }
        try {
            JSONObject next = credentials();
            if (next.optString("target").isEmpty()) throw new Exception("请先登录并选择电脑，或展开下方输入识别码");
            int selectedPort = port.getText().toString().trim().isEmpty() ? 9443 : Integer.parseInt(port.getText().toString().trim());
            if (selectedPort < 1024 || selectedPort > 65535) throw new Exception("电脑插件端口应为 1024–65535");
            next.put("port", selectedPort);
            config = next;
            new SecureSession(this, "natpierce").save(config);
            Intent permission = VpnService.prepare(this);
            openWhenReady = true;
            if (permission == null) startConnection();
            else startActivityForResult(permission, 1);
        } catch (NumberFormatException invalid) {
            progress("请输入有效的电脑插件端口", true);
        } catch (Exception failure) {
            progress(message(failure), true);
        }
    }

    private void startConnection() {
        try {
            NetworkSettings.pauseVpn(this, "easytier");
            if (EasyTierVpnService.running) EasyTierVpnService.disconnect(this);
            feedback = "";
            resumeVerifiedSync = false;
            awaitingStart = true;
            startForegroundService(new Intent(this, NatPierceVpnService.class).setAction("connect"));
            renderStatus();
        } catch (Exception failure) {
            awaitingStart = false;
            openWhenReady = false;
            progress("无法启动皎月连，请重新打开应用后重试", true);
        }
    }

    private void openChat() {
        openWhenReady = false;
        startActivity(new Intent(this, MainActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra("networkChanged", true));
        finish();
    }

    private void renderStatus() {
        if (status == null) return;
        if (NatPierceVpnService.running) {
            awaitingStart = false;
            feedback = "";
        }
        // Keep recovery active across the gap between releasing a verified tunnel and starting its replacement.
        if (!openWhenReady) resumeVerifiedSync = false;
        else if (NatPierceVpnService.waitingForSync() || NatPierceVpnService.isRestoring()) resumeVerifiedSync = true;
        SessionService.waitingOnNatPiercePage = visible && resumeVerifiedSync;
        boolean editable = !busy && !awaitingStart && !NatPierceVpnService.running;
        for (View view : new View[]{login, refresh, manual, logout, user, password, code, accessPassword, port}) {
            view.setEnabled(editable);
            view.setAlpha(editable ? 1f : .55f);
        }
        login.setText("login".equals(activeAction) ? "登录中…" : "登录账号");
        refresh.setText("refresh".equals(activeAction) ? "刷新中…" : "刷新电脑");
        logout.setText("logout".equals(activeAction) ? "退出中…" : "退出账号并清除本机皎月连信息");

        boolean hasTarget = !config.optString("target").isEmpty();
        boolean syncing = NatPierceVpnService.waitingForSync();
        boolean pending = awaitingStart || NatPierceVpnService.connecting || NatPierceVpnService.releasing() || syncing;
        connect.setEnabled(!busy && !pending);
        connect.setAlpha(connect.isEnabled() ? 1f : .55f);
        connect.setText(
            NatPierceVpnService.ready ? "返回聊天"
                : NatPierceVpnService.releasing() ? "正在断开…"
                : syncing ? "正在同步…"
                : pending ? "正在连接…"
                : NatPierceVpnService.running ? "重试聊天连接"
                : "一键连接并进入聊天"
        );
        disconnect.setEnabled(NatPierceVpnService.running);
        disconnect.setAlpha(NatPierceVpnService.running ? 1f : .45f);

        String activeName = NatPierceVpnService.currentTargetName();
        String selectedName = activeName.isEmpty() ? config.optString("targetName", config.optString("target")) : activeName;
        String label = hasTarget || !activeName.isEmpty() ? "已选择电脑：" + selectedName : "尚未选择电脑";
        JSONObject verified = config.optJSONObject("verifiedTarget");
        if (verified != null && !verified.optString("targetName").isEmpty() && !selectedName.equals(verified.optString("targetName"))) {
            label += "\n上次验证通过：" + verified.optString("targetName");
        }
        targetLabel.setText(label);
        status.setText(awaitingStart ? "正在启动皎月连…" : feedback.isEmpty() ? NatPierceVpnService.state : feedback);

        if (visible && openWhenReady && NatPierceVpnService.ready) openChat();
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == 1) {
            if (result == RESULT_OK) startConnection();
            else {
                openWhenReady = false;
                progress("未授予 VPN 权限，连接尚未启动", true);
            }
        }
    }

    @Override protected void onStart() {
        super.onStart();
        visible = true;
        IntentFilter filter = new IntentFilter(NatPierceVpnService.UPDATE);
        if (android.os.Build.VERSION.SDK_INT >= 33) registerReceiver(updates, filter, RECEIVER_NOT_EXPORTED);
        else registerReceiver(updates, filter);
        renderStatus();
    }

    @Override protected void onStop() {
        visible = false;
        SessionService.waitingOnNatPiercePage = false;
        unregisterReceiver(updates);
        super.onStop();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putBoolean("openWhenReady", openWhenReady);
        state.putBoolean("resumeVerifiedSync", resumeVerifiedSync);
        state.putBoolean("advancedOpen", advancedOpen);
        super.onSaveInstanceState(state);
    }

    @Override protected void onDestroy() {
        UiPalette.release(this);
        super.onDestroy();
    }
}
