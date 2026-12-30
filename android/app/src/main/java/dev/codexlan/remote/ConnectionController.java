package dev.codexlan.remote;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.net.VpnService;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.DynamicDrawableSpan;
import android.text.style.ImageSpan;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;
import org.json.JSONObject;

/** Owns pairing guide, LAN discovery, connection switching, and EasyTier configuration UI. */
final class ConnectionController {
    interface Host {
        RemoteApi api();
        int generation();
        JSONObject currentState();
        String selectedThreadId();
        boolean isSending();
        boolean isVisible();
        boolean isGuideVisible();
        LinearLayout currentRoot();
        void onPaired(RemoteApi client);
        void onConnectionSwitched(RemoteApi candidate, JSONObject verified, String mode) throws Exception;
        default SmartRoutePolicy.Link smartRouteLink() { return SmartRoutePolicy.Link.BLOCKED; }
        default void onSmartRouteSwitched(RemoteApi candidate, JSONObject verified, String mode) throws Exception {
            onConnectionSwitched(candidate, verified, mode);
        }
        void onLeaveGuide();
        void onOpenConnectionGuide();
        void onOpenNatPierce();
        void onRenderState(JSONObject state);
    }

    private final Activity activity;
    private final UiKit ui;
    private final SecureSession storage;
    private final ExecutorService worker;
    private final Host host;
    private final SmartRouteController smartRoutes;

    private LinearLayout pairingProgressCard;
    private TextView pairingProgressText;
    private ProgressBar pairingSpinner;
    private Button pairingContinue, pairingRescan;
    private Runnable pairingRefreshControls;
    private Consumer<String> pairingInput;
    private PopupWindow activePopup;
    private Dialog activeDialog;
    private Consumer<String> easyTierScan;
    private Handler easyTierHandler;
    private Runnable easyTierRefresh;
    private final Handler routeHandler = new Handler(Looper.getMainLooper());
    private volatile int routeRequest;

    ConnectionController(Activity activity, UiKit ui, SecureSession storage, ExecutorService worker, Host host) {
        this.activity = activity;
        this.ui = ui;
        this.storage = storage;
        this.worker = worker;
        this.host = host;
        smartRoutes = new SmartRouteController(activity, worker, host,
            () -> activePopup != null || activeDialog != null, ui::toast);
    }

    void startSmartRoute() { smartRoutes.start(); }
    void stopSmartRoute() { smartRoutes.stop(); }

    void lockManualRoute() {
        routeRequest++;
        smartRoutes.stop();
        NetworkSettings.setSmartRoute(activity, false);
    }

    boolean hasPairingUi() {
        return pairingProgressCard != null && pairingProgressCard.getVisibility() == View.VISIBLE;
    }

    String networkModeLabel() {
        String mode = NetworkSettings.preferences(activity).getString("networkMode", "");
        if ("natpierce".equals(mode)) return "皎月连网络  ›";
        String prefix = NetworkSettings.smartRouteEnabled(activity) ? "智能 · " : "";
        if ("lan".equals(mode)) return prefix + "局域网直连  ›";
        if ("easytier".equals(mode)) return prefix + "EasyTier 网络  ›";
        return "连接方式  ›";
    }

    void dismissPopups() {
        if (activePopup != null) {
            activePopup.dismiss();
            activePopup = null;
        }
    }

    void close() {
        routeRequest++;
        stopSmartRoute();
        routeHandler.removeCallbacksAndMessages(null);
        dismissPopups();
        if (easyTierHandler != null && easyTierRefresh != null) {
            easyTierHandler.removeCallbacks(easyTierRefresh);
        }
        easyTierHandler = null;
        easyTierRefresh = null;
        if (activeDialog != null && activeDialog.isShowing()) {
            activeDialog.dismiss();
        }
        activeDialog = null;
        pairingInput = null;
        pairingRefreshControls = null;
    }

    void buildGuide(LinearLayout page) {
        ScrollView formScroll = new ScrollView(activity);
        formScroll.setFillViewport(true);
        LinearLayout form = ui.vertical();
        formScroll.addView(form);
        page.addView(formScroll, new LinearLayout.LayoutParams(-1, 0, 1));

        pairingProgressCard = ui.vertical();
        pairingProgressCard.setPadding(ui.dp(18), ui.dp(14), ui.dp(18), ui.dp(18));
        pairingProgressCard.setBackground(ui.rounded(ui.surface(31, 39, 35), 20));
        form.addView(pairingProgressCard);
        pairingProgressCard.setVisibility(View.GONE);

        pairingProgressText = ui.text("正在完成配对…", 15, ui.accent);
        pairingProgressCard.addView(pairingProgressText);
        pairingSpinner = new ProgressBar(activity);
        pairingProgressCard.addView(pairingSpinner, new LinearLayout.LayoutParams(ui.dp(28), ui.dp(28)));
        pairingContinue = ui.button("继续配对");
        pairingProgressCard.addView(pairingContinue);
        pairingContinue.setOnClickListener(v -> continuePendingPairing());
        pairingRescan = ui.secondaryButton("重新扫码");
        pairingProgressCard.addView(pairingRescan);
        pairingRescan.setOnClickListener(v -> {
            PairingCoordinator.discard(activity);
            refreshPairingUi();
            activity.startActivityForResult(new Intent(activity, PairingScanActivity.class), 204);
        });

        LinearLayout network = ui.vertical();
        network.setPadding(ui.dp(16), ui.dp(10), ui.dp(16), ui.dp(12));
        network.setBackground(ui.cardSurface(28, 28, 28, 20));
        LinearLayout.LayoutParams networkSpace = new LinearLayout.LayoutParams(-1, -2);
        networkSpace.topMargin = ui.dp(6);
        network.addView(ui.text("连接方式", 12, ui.muted));
        RadioGroup modes = new RadioGroup(activity);
        modes.setOrientation(LinearLayout.HORIZONTAL);
        RadioButton lan = new RadioButton(activity);
        RadioButton et = new RadioButton(activity);
        lan.setText("局域网直连");
        et.setText("EasyTier 网络");
        lan.setTextSize(14);
        et.setTextSize(14);
        lan.setTextColor(ui.foreground);
        et.setTextColor(ui.foreground);
        lan.setId(View.generateViewId());
        et.setId(View.generateViewId());
        modes.addView(lan, new LinearLayout.LayoutParams(0, ui.dp(44), 1));
        modes.addView(et, new LinearLayout.LayoutParams(0, ui.dp(44), 1));
        network.addView(modes);

        TextView networkHint = ui.text("", 12, ui.muted);
        networkHint.setPadding(0, ui.dp(2), 0, ui.dp(2));
        network.addView(networkHint);
        Button easytier = ui.secondaryButton("设置 EasyTier 组网");
        network.addView(easytier);
        easytier.setOnClickListener(v -> easyTierDialog());
        form.addView(network, networkSpace);

        LinearLayout lanCard = ui.vertical();
        lanCard.setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(16));
        lanCard.setBackground(ui.cardSurface(28, 28, 28, 22));
        LinearLayout.LayoutParams lanSpace = new LinearLayout.LayoutParams(-1, -2);
        lanSpace.topMargin = ui.dp(14);
        form.addView(lanCard, lanSpace);
        lanCard.addView(ui.text("局域网直连", 18, ui.foreground));
        addLanConnection(lanCard, page);

        LinearLayout natCard = ui.vertical();
        natCard.setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(16));
        natCard.setBackground(ui.cardSurface(28, 28, 28, 22));
        LinearLayout.LayoutParams natSpace = new LinearLayout.LayoutParams(-1, -2);
        natSpace.topMargin = ui.dp(14);
        natCard.addView(ui.text("皎月连（异地组网）", 16, ui.foreground));
        natCard.addView(ui.text("不在同一 Wi-Fi 时，登录皎月连并一键穿透直连电脑。", 12, ui.muted));
        Button natpierce = ui.secondaryButton("皎月连 · 登录并连接电脑");
        natCard.addView(natpierce);
        natpierce.setOnClickListener(v -> host.onOpenNatPierce());
        form.addView(natCard, natSpace);

        LinearLayout card = ui.vertical();
        card.setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(16));
        card.setBackground(ui.cardSurface(28, 28, 28, 22));
        LinearLayout.LayoutParams cardSpace = new LinearLayout.LayoutParams(-1, -2);
        cardSpace.topMargin = ui.dp(14);
        form.addView(card, cardSpace);
        card.addView(ui.text("扫码添加电脑（可选）", 16, ui.foreground));

        Button scan = ui.button("扫码添加电脑");
        UiIcon scanIcon = new UiIcon("scan", ui.background);
        scanIcon.setBounds(0, 0, ui.dp(20), ui.dp(20));
        SpannableString scanLabel = new SpannableString("\uFFFC  扫码添加电脑");
        scanLabel.setSpan(new ImageSpan(scanIcon, DynamicDrawableSpan.ALIGN_BOTTOM), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        scan.setText(scanLabel);
        scan.setGravity(Gravity.CENTER);
        scan.setContentDescription("扫码添加电脑");
        card.addView(scan);
        scan.setOnClickListener(v -> activity.startActivityForResult(new Intent(activity, PairingScanActivity.class), 204));

        Button paste = ui.secondaryButton("粘贴配对信息");
        card.addView(paste);

        TextView manual = ui.text("手动输入配对信息  ›", 13, ui.muted);
        manual.setTextIsSelectable(false);
        manual.setGravity(Gravity.CENTER);
        manual.setBackground(ui.pressable(ui.rounded(Color.TRANSPARENT, 12), 12, false));
        manual.setPadding(0, ui.dp(14), 0, ui.dp(10));
        card.addView(manual);

        LinearLayout fields = ui.vertical();
        fields.setVisibility(View.GONE);
        card.addView(fields);

        EditText address = ui.field("电脑地址，例如 IP:9443");
        EditText fingerprint = ui.field("电脑证书指纹");
        EditText code = ui.field("配对码");
        address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        fingerprint.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        code.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        for (EditText input : new EditText[]{address, fingerprint, code}) {
            input.setBackground(ui.rounded(ui.surface(42, 42, 42), 14));
            fields.addView(input);
        }

        TextView feedback = ui.text("配对二维码只在手机本地识别。", 12, ui.muted);
        card.addView(feedback);
        Button pair = ui.button("配对并连接");
        pair.setVisibility(View.GONE);
        card.addView(pair);

        manual.setOnClickListener(v -> {
            boolean show = fields.getVisibility() != View.VISIBLE;
            fields.setVisibility(show ? View.VISIBLE : View.GONE);
            pair.setVisibility(show ? View.VISIBLE : View.GONE);
            manual.setText(show ? "收起手动填写  ⌃" : "手动输入配对信息  ›");
        });

        modes.setOnCheckedChangeListener((group, id) -> {
            boolean direct = id == lan.getId();
            if (host.api() == null) {
                lockManualRoute();
                NetworkSettings.preferences(activity).edit().putString("networkMode", direct ? "lan" : "easytier").apply();
            }
            easytier.setVisibility(direct || host.api() != null ? View.GONE : View.VISIBLE);
            networkHint.setText(direct
                ? "手机和电脑连接同一 Wi-Fi，即可直接配对。"
                : "适合异地连接，先完成组网，再扫描电脑配对码。");
        });
        modes.check("easytier".equals(NetworkSettings.preferences(activity).getString("networkMode", "lan")) ? et.getId() : lan.getId());

        pairingRefreshControls = () -> {
            boolean idle = !PairingCoordinator.busy();
            scan.setEnabled(idle);
            paste.setEnabled(idle);
            pair.setEnabled(idle && host.api() == null);
        };

        final PairingInfo[] scanned = {null};
        pairingInput = value -> {
            try {
                PairingCoordinator.discard(activity);
                PairingInfo info = PairingInfo.parse(value, System.currentTimeMillis());
                scanned[0] = info;
                address.setText(info.address);
                fingerprint.setText(info.fingerprint);
                code.setText(info.code);
                fields.setVisibility(View.VISIBLE);
                pair.setVisibility(View.VISIBLE);
                manual.setText("收起配对信息  ⌃");
                feedback.setText(info.easytier == null
                    ? "已读取配对信息，确认电脑地址后即可连接。"
                    : "已读取 EasyTier 入网与配对信息。点击下方确认导入，网络密钥不显示。");
                pair.setText(info.easytier == null ? "配对并连接" : "加入 EasyTier 并配对");
                if (host.api() == null && !"existing".equals(info.networkMode)) {
                    modes.check(info.easytier == null ? lan.getId() : et.getId());
                }
            } catch (Exception e) {
                scanned[0] = null;
                code.setText("");
                pair.setVisibility(View.GONE);
                feedback.setText(e.getMessage());
            }
        };

        paste.setOnClickListener(v -> {
            ClipboardManager clipboard = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipboard == null || clipboard.getPrimaryClip() == null || clipboard.getPrimaryClip().getItemCount() == 0) {
                feedback.setText("请先复制电脑端的完整配对信息");
                return;
            }
            pairingInput.accept(clipboard.getPrimaryClip().getItemAt(0).coerceToText(activity).toString());
        });

        View.OnClickListener pairAction = v -> {
            try {
                RemoteApi candidate = new RemoteApi(
                    MobileState.connectionAddress(address.getText().toString()),
                    fingerprint.getText().toString(),
                    null
                );
                String pairCode = code.getText().toString().trim();
                if (pairCode.isEmpty()) throw new Exception("请输入配对码");
                pair.setEnabled(false);
                scan.setEnabled(false);
                paste.setEnabled(false);
                feedback.setText("正在验证电脑并配对…");

                Consumer<String> failed = message -> {
                    if (activity.isDestroyed()) return;
                    pair.setEnabled(true);
                    scan.setEnabled(true);
                    paste.setEnabled(true);
                    feedback.setText("连接失败：" + message);
                };

                Runnable sendPair = () -> worker.execute(() -> {
                    try {
                        JSONObject result = candidate.call(
                            "POST",
                            "/v1/pair",
                            new JSONObject().put("code", pairCode).put("name", Build.MODEL),
                            null
                        );
                        boolean nat = NatPierceVpnService.ownsAddress(candidate.address);
                        try (PairingHandshake.Pending issued = PairingHandshake.Pending.issued(candidate, result)) {
                            JSONObject connection = new JSONObject()
                                .put("address", candidate.address)
                                .put("fingerprint", candidate.fingerprint)
                                .put("token", candidate.token);
                            if (nat) connection.put("addresses", new JSONObject().put("natpierce", candidate.address));
                            storage.save(connection);
                            issued.saved();
                        }
                        if (nat) {
                            NetworkSettings.preferences(activity).edit().putString("networkMode", "natpierce").apply();
                            NatPierceVpnService.computerConnected(candidate.address);
                        }
                        activity.runOnUiThread(() -> {
                            if (activity.isDestroyed()) return;
                            pairingInput = null;
                            scanned[0] = null;
                            code.setText("");
                            host.onPaired(candidate);
                        });
                    } catch (Exception e) {
                        activity.runOnUiThread(() -> failed.accept(ui.error(e)));
                    }
                });

                PairingInfo info = scanned[0];
                if (info != null && info.easytier != null) {
                    if (!candidate.address.equals(info.address)
                        || !candidate.fingerprint.equals(info.fingerprint)
                        || !pairCode.equals(info.code)) {
                        failed.accept("配对信息已修改，请重新扫码确认");
                        return;
                    }
                    feedback.setText("请确认导入 EasyTier 组网配置…");
                    ui.showChatDialog(new AlertDialog.Builder(activity)
                        .setTitle("加入 EasyTier 网络？")
                        .setMessage(
                            "网络：" + info.easytier.getString("name")
                                + "\n手机虚拟地址："
                                + (info.easytier.optBoolean("dhcp") ? "自动分配（DHCP）" : info.easytier.getString("cidr"))
                                + "\n\n将导入二维码中的网络参数并启动本 App 的 VPN，再验证电脑证书和配对。已有组网配置将被替换。"
                        )
                        .setNegativeButton("取消", (d, w) -> failed.accept("已取消导入"))
                        .setPositiveButton("确认加入并配对", (d, w) -> joinPairingNetwork(info, failed))
                        .setOnCancelListener(d -> failed.accept("已取消导入")));
                } else {
                    if (info != null && "lan".equals(info.networkMode)) {
                        NetworkSettings.preferences(activity).edit().putString("networkMode", "lan").apply();
                        if (EasyTierVpnService.running) EasyTierVpnService.disconnect(activity);
                    }
                    sendPair.run();
                }
            } catch (Exception e) {
                pair.setEnabled(host.api() == null);
                scan.setEnabled(true);
                paste.setEnabled(true);
                feedback.setText(ui.error(e));
            }
        };
        pair.setOnClickListener(v -> {
            if (host.api() == null) pairAction.onClick(v);
        });

        TextView footer = ui.text("连接后可继续对话、查看进度和处理审批。", 12, ui.muted);
        footer.setGravity(Gravity.CENTER);
        footer.setPadding(0, ui.dp(18), 0, ui.dp(10));
        form.addView(footer);
        refreshPairingUi();

        if (host.api() != null) {
            pair.setEnabled(false);
            footer.setText("已配对电脑，可在上方扫描并切换局域网连接。");
            Button back = ui.secondaryButton("返回当前对话");
            back.setBackground(ui.rounded(ui.surface(42, 42, 42), 16));
            form.addView(back);
            back.setOnClickListener(v -> host.onLeaveGuide());
        }
    }

    void showLanComputers() {
        dismissPopups();
        Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout card = new LinearLayout(activity) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                // Leave a full line for the address even with a landscape keyboard.
                boolean tight = MeasureSpec.getMode(heightSpec) != MeasureSpec.UNSPECIFIED
                    && MeasureSpec.getSize(heightSpec) < ui.dp(150);
                setPadding(0, tight ? 0 : ui.dp(10), 0, tight ? 0 : ui.dp(12));
                super.onMeasure(widthSpec, heightSpec);
            }
        };
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(ui.rounded(ui.background, 24));
        card.setClipToOutline(true);
        card.setFocusableInTouchMode(true);

        LinearLayout header = new LinearLayout(activity);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(ui.dp(20), 0, ui.dp(8), 0);
        TextView title = ui.text("局域网直连", 18, ui.foreground);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setTextIsSelectable(false);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        Button close = ui.icon("close", "关闭", false);
        close.setStateListAnimator(null);
        close.setOnClickListener(view -> dialog.dismiss());
        header.addView(close, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
        card.addView(header);

        ScrollView scroll = new ScrollView(activity);
        LinearLayout form = ui.vertical();
        form.setPadding(ui.dp(20), 0, ui.dp(20), ui.dp(8));
        Button discover = addLanConnection(form, host.currentRoot());
        scroll.addView(form);
        card.addView(scroll, new LinearLayout.LayoutParams(-1, -2, 1));
        dialog.setContentView(card);
        dialog.setCanceledOnTouchOutside(true);
        activeDialog = dialog;
        dialog.setOnDismissListener(d -> { if (activeDialog == dialog) activeDialog = null; });
        Window window = dialog.getWindow();
        if (window != null) {
            int screenWidth = activity.getResources().getDisplayMetrics().widthPixels;
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.setDimAmount(.45f);
            window.setLayout(Math.min(ui.dp(440), screenWidth - ui.dp(32)), WindowManager.LayoutParams.WRAP_CONTENT);
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                | WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
        }
        card.requestFocus();
        dialog.show();
        discover.performClick();
    }

    private Button addLanConnection(LinearLayout card, LinearLayout page) {
        return addDirectConnection(card, page, null);
    }

    private Button addDirectConnection(LinearLayout card, LinearLayout page, EditText virtualAddress) {
        boolean easyTier = virtualAddress != null;
        TextView hint = ui.text("两台设备需在同一局域网，电脑端开启免扫码连接。", 13, ui.muted);
        hint.setPadding(0, 0, 0, ui.dp(6));
        hint.setTextIsSelectable(false);
        card.addView(hint);
        Button discover = ui.button("扫描局域网电脑");
        discover.setStateListAnimator(null);
        card.addView(discover);
        TextView feedback = ui.text("", 13, ui.muted);
        feedback.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        feedback.setVisibility(View.GONE);
        card.addView(feedback);
        LinearLayout results = ui.vertical();
        card.addView(results);
        EditText address = easyTier ? virtualAddress : ui.field("手动输入电脑 IP:端口");
        if (!easyTier && host.api() != null) {
            try {
                List<String> remembered = ConnectionHistory.addresses(storage.load());
                JSONObject state = host.currentState();
                JSONObject hints = state == null ? null : state.optJSONObject("connectionAddresses");
                String saved = remembered.isEmpty() ? (hints == null ? "" : hints.optString("lan")) : remembered.get(0);
                if (!saved.isEmpty()) address.setText(saved.replace("https://", ""));
            } catch (Exception ignored) { /* Discovery and manual entry still work. */ }
        }
        address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        address.setImeOptions(EditorInfo.IME_ACTION_GO | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        address.setBackground(ui.cardSurface(38, 38, 38, 14));
        card.addView(address);
        Button direct = ui.secondaryButton("直接连接");
        direct.setStateListAnimator(null);
        card.addView(direct);
        if (easyTier) {
            hint.setVisibility(View.GONE);
            discover.setVisibility(View.GONE);
            direct.setText("一键连接并返回聊天");
            direct.setBackground(ui.rounded(ui.accent, 14));
            direct.setTextColor(ui.background);
        }

        class LanPicker {
            boolean busy;
            boolean visible() {
                return !activity.isDestroyed() && host.currentRoot() == page && card.isAttachedToWindow();
            }
            void status(boolean working, String text) {
                busy = working;
                discover.setEnabled(!working);
                direct.setEnabled(!working);
                for (int i = 0; i < results.getChildCount(); i++) results.getChildAt(i).setEnabled(!working);
                setFeedback(feedback, text);
            }
            void scan() {
                if (busy) return;
                results.removeAllViews();
                status(true, "正在扫描同一局域网的电脑…");
                worker.execute(() -> {
                    try {
                        List<JSONObject> computers = LanDiscovery.find(activity);
                        activity.runOnUiThread(() -> {
                            if (!visible()) return;
                            discover.setText("重新扫描");
                            status(false, computers.isEmpty() ? "未发现电脑，可手动输入地址。" : "点选电脑即可连接");
                            for (JSONObject computer : computers) {
                                String target = computer.optString("address");
                                String fingerprint = computer.optString("fingerprint");
                                boolean known = host.api() != null && host.api().fingerprint.equals(fingerprint);
                                String name = computer.optString("deviceName", "Codex 电脑").replaceAll("[\\p{Cntrl}]", " ");
                                Button item = ui.secondaryButton(name + (known ? " · 已配对" : "") + "\n" + target.substring(8));
                                item.setSingleLine(false);
                                item.setMaxLines(3);
                                item.getLayoutParams().height = LinearLayout.LayoutParams.WRAP_CONTENT;
                                item.setMinHeight(ui.dp(56));
                                item.setOnClickListener(v -> choose(target, fingerprint));
                                results.addView(item);
                            }
                        });
                    } catch (Exception error) {
                        activity.runOnUiThread(() -> { if (visible()) status(false, ui.error(error)); });
                    }
                });
            }
            volatile boolean detached;
            RemoteApi waitForComputer(String target, RemoteApi original) throws Exception {
                // DHCP can complete several seconds before the peer accepts HTTPS.
                // Only retry read-only requests, never repeat an authorization POST.
                RemoteApi candidate = original == null ? null
                    : new RemoteApi(MobileState.connectionAddress(target), original.fingerprint, original.token);
                long started = android.os.SystemClock.elapsedRealtime();
                for (int attempt = 0; ; attempt++) {
                    if (detached || !EasyTierVpnService.ownsAddress(target)) throw new Exception("EasyTier 连接已取消");
                    try {
                        if (candidate == null) candidate = LanDiscovery.candidate(target, 3000);
                        if (candidate.token != null) DirectConnection.verifyEasyTier(candidate);
                        else candidate.probe("/v1/info", 3500);
                        return candidate;
                    } catch (Exception error) {
                        long elapsed = android.os.SystemClock.elapsedRealtime() - started;
                        if (!ReconnectPolicy.waitForEasyTier(error, elapsed)) throw error;
                        int retry = attempt + 1;
                        activity.runOnUiThread(() -> {
                            if (visible()) status(true, "正在等待 EasyTier 连接电脑，已等 " + elapsed / 1000 + " 秒");
                        });
                        Thread.sleep(Math.min(1500, ReconnectPolicy.lanDelay(retry)));
                    }
                }
            }
            void choose(String target, String fingerprint) {
                if (busy) return;
                if (easyTier && !EasyTierVpnService.ownsAddress(target)) {
                    status(false, "请填写同一 EasyTier 子网内的电脑地址，并等待组网就绪");
                    return;
                }
                if (host.isSending() || PairingCoordinator.busy()) {
                    status(false, "请等待当前发送或配对结束");
                    return;
                }
                RemoteApi original = host.api();
                if (original != null && original.hasActiveUploads()) {
                    status(false, "请等待文件传输完成");
                    return;
                }
                lockManualRoute();
                int epoch = host.generation();
                status(true, easyTier ? "正在等待电脑响应…" : "正在验证电脑身份…");
                worker.execute(() -> {
                    try {
                        RemoteApi candidate = easyTier ? waitForComputer(target, original)
                            : fingerprint == null ? LanDiscovery.candidate(target) : new RemoteApi(target, fingerprint, null);
                        activity.runOnUiThread(() -> {
                            if (!valid(original, epoch)) return;
                            if (original == null || original.fingerprint.equals(candidate.fingerprint)) {
                                if (original != null) candidate.token = original.token;
                                connect(original, epoch, candidate);
                                return;
                            }
                            ui.showChatDialog(new AlertDialog.Builder(activity).setTitle("切换到另一台电脑？")
                                .setMessage(candidate.address + "\n这会替换当前手机配对并清空未发送的文字草稿。返回原电脑时需重新连接。")
                                .setPositiveButton("切换电脑", (d, w) -> { if (valid(original, epoch)) connect(original, epoch, candidate); })
                                .setNegativeButton("取消", (d, w) -> status(false, "请选择电脑"))
                                .setOnCancelListener(d -> status(false, "请选择电脑")));
                        });
                    } catch (Exception error) {
                        String reason = easyTier && (error instanceof java.io.IOException
                            || error instanceof RemoteApi.ApiException || error instanceof org.json.JSONException)
                            ? ConnectionFailure.describe(error) : ui.error(error);
                        activity.runOnUiThread(() -> { if (visible()) status(false, reason); });
                    }
                });
            }
            boolean valid(RemoteApi original, int epoch) {
                if (!visible()) return false;
                if (host.api() == original && host.generation() == epoch && !host.isSending() && !PairingCoordinator.busy()
                        && (original == null || !original.hasActiveUploads())) return true;
                status(false, "连接状态已变化，请重新选择");
                return false;
            }
            void connect(RemoteApi original, int epoch, RemoteApi candidate) {
                status(true, "正在连接电脑…");
                boolean newPairing = candidate.token == null;
                worker.execute(() -> {
                    PairingHandshake.Pending pending = null;
                    try {
                        if (newPairing) {
                            JSONObject info = candidate.call("GET", "/v1/info", null, null);
                            if (!info.optBoolean("lanNoPair")) throw new Exception(easyTier ? "请在电脑插件开启局域网和组网免扫码连接" : "请在电脑端开启局域网免扫码连接");
                            if (Thread.currentThread().isInterrupted() || detached) return;
                            JSONObject result = candidate.call("POST", "/v1/lan-connect", new JSONObject().put("name", Build.MODEL), null);
                            pending = PairingHandshake.Pending.issued(candidate, result);
                        }
                        // Paired EasyTier sessions were already verified by waitForComputer.
                        if (easyTier && newPairing) DirectConnection.verifyEasyTier(candidate);
                        JSONObject verified = easyTier ? null : DirectConnection.verifyLan(candidate);
                        PairingHandshake.Pending issued = pending;
                        activity.runOnUiThread(() -> {
                            try (issued) {
                                if (!valid(original, epoch)) return;
                                if (easyTier && !EasyTierVpnService.ownsAddress(candidate.address)) throw new Exception("EasyTier 连接已变化，请重试");
                                String mode = EasyTierVpnService.ownsAddress(candidate.address) ? "easytier"
                                    : NatPierceVpnService.ownsAddress(candidate.address) ? "natpierce" : "lan";
                                NetworkSettings.saveVerified(activity, original, candidate, mode);
                                if (issued != null) issued.saved();
                                if ("lan".equals(mode)) {
                                    EasyTierVpnService.disconnect(activity);
                                    NatPierceVpnService.disconnect(activity);
                                } else if ("natpierce".equals(mode)) NatPierceVpnService.computerConnected(candidate.address);
                                PairingCoordinator.discard(activity);
                                pairingInput = null;
                                if (activeDialog != null && activeDialog.isShowing()) activeDialog.dismiss();
                                if (original == null || !original.fingerprint.equals(candidate.fingerprint)) host.onPaired(candidate);
                                else {
                                    original.cancel();
                                    if (host.isGuideVisible()) host.onLeaveGuide();
                                    host.onConnectionSwitched(candidate, easyTier ? MobileState.offline(host.currentState()) : verified.put("online", true), mode);
                                }
                                ui.toast("电脑验证成功，正在同步聊天");
                            } catch (Exception error) {
                                status(false, ui.error(error));
                            }
                        });
                    } catch (Exception error) {
                        if (pending != null) pending.close();
                        String reason = newPairing && pending == null && error instanceof RemoteApi.ApiException
                            ? ConnectionFailure.pairing(error)
                            : easyTier && (error instanceof java.io.IOException || error instanceof RemoteApi.ApiException)
                                ? ConnectionFailure.describe(error) : ui.error(error);
                        activity.runOnUiThread(() -> { if (visible()) status(false, "连接失败：" + reason); });
                    }
                });
            }
        }
        LanPicker picker = new LanPicker();
        if (easyTier) card.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            public void onViewAttachedToWindow(View view) { picker.detached = false; }
            public void onViewDetachedFromWindow(View view) { picker.detached = true; }
        });
        discover.setOnClickListener(v -> picker.scan());
        direct.setOnClickListener(v -> picker.choose(address.getText().toString(), null));
        address.setOnEditorActionListener((view, action, event) -> {
            if (action != EditorInfo.IME_ACTION_GO) return false;
            if (direct.isEnabled()) direct.performClick();
            return true;
        });
        return easyTier ? direct : discover;
    }

    private static void setFeedback(TextView view, String message) {
        String text = message == null ? "" : message;
        view.setText(text);
        view.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void joinPairingNetwork(PairingInfo info, Consumer<String> failed) {
        try {
            lockManualRoute();
            PairingCoordinator.prepare(activity, info);
            continuePendingPairing();
        } catch (Exception error) {
            failed.accept(ui.error(error));
        }
    }

    private void continuePendingPairing() {
        try {
            Intent permission = VpnService.prepare(activity);
            if (permission == null) {
                PairingCoordinator.start(activity);
            } else {
                activity.startActivityForResult(permission, 205);
            }
            refreshPairingUi();
        } catch (Exception error) {
            ui.toast(ui.error(error));
        }
    }

    void refreshPairingUi() {
        if (!host.isGuideVisible() || host.api() != null) return;
        try {
            JSONObject saved = storage.load();
            if (saved != null) {
                pairingInput = null;
                host.onPaired(new RemoteApi(saved.getString("address"), saved.getString("fingerprint"), saved.getString("token")));
                return;
            }
            JSONObject pending = PairingCoordinator.pending(activity);
            if (pairingProgressCard == null) return;
            pairingProgressCard.setVisibility(pending == null ? View.GONE : View.VISIBLE);
            boolean busy = PairingCoordinator.busy();
            if (pending != null) {
                boolean uncertain = "submitting".equals(pending.optString("phase"));
                String message = PairingCoordinator.message();
                pairingProgressText.setText(message.isEmpty()
                    ? (uncertain ? "上次配对结果未确认，请重新扫码" : "入网流程尚未完成，点击继续配对")
                    : message);
                pairingProgressText.setTextColor(PairingCoordinator.failed() ? ui.surface(241, 175, 157) : ui.accent);
                pairingSpinner.setVisibility(busy ? View.VISIBLE : View.GONE);
                pairingContinue.setVisibility(!busy && !uncertain ? View.VISIBLE : View.GONE);
                pairingRescan.setVisibility(busy ? View.GONE : View.VISIBLE);
            }
            if (pairingRefreshControls != null) pairingRefreshControls.run();
        } catch (Exception error) {
            ui.toast("无法恢复配对流程，请重新扫码");
        }
    }

    void connectionModeDialog(View anchor) {
        if (host.api() == null) {
            host.onOpenConnectionGuide();
            return;
        }
        if (host.isSending()) return;
        dismissPopups();
        LinearLayout card = ui.vertical();
        card.setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(10));
        card.setBackground(ui.cardSurface(40, 40, 40, 22));
        TextView title = ui.text("连接方式", 12, ui.muted);
        title.setTextIsSelectable(false);
        title.setPadding(ui.dp(12), ui.dp(6), ui.dp(10), ui.dp(6));
        card.addView(title);
        String current = NetworkSettings.preferences(activity).getString("networkMode", "lan");
        if (SmartRoutePolicy.supported(current)) addSmartRouteSwitch(card);
        addRoute(card, "局域网直连", "lan", current, this::showLanComputers);
        addRoute(card, "皎月连网络", "natpierce", current, host::onOpenNatPierce);
        addRoute(card, "EasyTier 网络", "easytier", current, this::easyTierDialog);
        boolean canRestore = NetworkSettings.canRestore(activity, current);
        if (canRestore && SessionService.phase != SessionService.ConnectionPhase.CONNECTED) {
            addNetworkRow(card, "停止重连", false, () -> {
                lockManualRoute();
                NetworkSettings.pauseVpn(activity, current);
                if ("natpierce".equals(current)) NatPierceVpnService.disconnect(activity);
                else EasyTierVpnService.disconnect(activity);
                ui.toast("已停止自动重连");
            });
        } else if (!canRestore && "easytier".equals(current)) {
            try {
                boolean configured = new SecureSession(activity, "easytier").load() != null;
                if (NetworkSettings.shouldOfferEasyTierReconnect(current, canRestore, configured)) {
                    addNetworkRow(card, "恢复 EasyTier 连接", false, () -> connectSavedRoute("easytier"));
                }
            } catch (Exception ignored) {}
        }
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(card);
        PopupWindow popup = AnchoredMenu.show(activity, anchor, scroll, ui.dp(268), false);
        activePopup = popup;
        popup.setOnDismissListener(() -> { if (activePopup == popup) activePopup = null; });
    }

    private void addSmartRouteSwitch(LinearLayout card) {
        Switch toggle = new Switch(activity);
        toggle.setText("智能线路 · 局域网优先");
        toggle.setContentDescription("智能线路，优先局域网，备用 EasyTier");
        toggle.setTextColor(ui.foreground);
        toggle.setTextSize(14);
        toggle.setMinHeight(ui.dp(48));
        toggle.setPadding(ui.dp(12), ui.dp(4), ui.dp(8), ui.dp(4));
        toggle.setSwitchPadding(ui.dp(8));
        toggle.setChecked(NetworkSettings.smartRouteEnabled(activity));
        toggle.setOnCheckedChangeListener((button, checked) -> {
            dismissPopups();
            if (!checked) {
                lockManualRoute();
                return;
            }
            String mode = NetworkSettings.preferences(activity).getString("networkMode", "");
            if (!SmartRoutePolicy.supported(mode) || host.api() == null) return;
            if (NetworkSettings.smartRoutePaused(activity)) {
                ui.toast("线路已暂停，请先手动恢复连接");
                return;
            }
            try {
                if (new SecureSession(activity, "easytier").load() == null) {
                    ui.toast("请先配置 EasyTier 网络");
                    return;
                }
                if (!EasyTierVpnService.running && NetworkSettings.availableForVpn(activity, true, false)
                        && VpnService.prepare(activity) != null) {
                    ui.toast("请先手动连接 EasyTier 并授予 VPN 权限");
                    return;
                }
            } catch (Exception unavailable) {
                ui.toast("暂时无法读取 EasyTier 配置或授权");
                return;
            }
            routeRequest++;
            NetworkSettings.setSmartRoute(activity, true);
            startSmartRoute();
            ui.toast("已开启智能线路，手动选线后将固定线路");
        });
        card.addView(toggle, new LinearLayout.LayoutParams(-1, -2));
    }

    private void addRoute(LinearLayout card, String name, String mode, String current, Runnable settings) {
        LinearLayout line = new LinearLayout(activity);
        card.addView(line);
        TextView label = ui.text(name, 15, ui.foreground);
        label.setTextIsSelectable(false);
        label.setGravity(Gravity.CENTER_VERTICAL);
        label.setPadding(ui.dp(12), 0, 0, 0);
        boolean selected = mode.equals(current);
        label.setSelected(selected);
        label.setBackground(ui.pressable(ui.rounded(selected ? ui.surface(52, 52, 52) : Color.TRANSPARENT, 12), 12, false));
        line.addView(label, new LinearLayout.LayoutParams(0, ui.dp(48), 1));
        Button configure = ui.icon("chevron", name + "设置", false);
        UiIcon arrow = new UiIcon("chevron", ui.muted);
        arrow.setBounds(0, 0, ui.dp(16), ui.dp(16));
        configure.setPadding(ui.dp(16), 0, ui.dp(16), 0);
        configure.setCompoundDrawables(arrow, null, null, null);
        line.addView(configure, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
        configure.setOnClickListener(v -> {
            dismissPopups();
            settings.run();
        });
        label.setOnClickListener(v -> {
            dismissPopups();
            lockManualRoute();
            connectSavedRoute(mode);
        });
    }

    private static final int VPN_NAT = 209;
    private static final int VPN_ET = 210;

    void reconnect() {
        String mode = NetworkSettings.preferences(activity).getString("networkMode", "lan");
        if (!"lan".equals(mode)) {
            connectSavedRoute(mode);
            return;
        }
        routeRequest++;
        try {
            activity.startForegroundService(new Intent(activity, SessionService.class).setAction("refresh")
                .putExtra("threadId", host.selectedThreadId()));
        } catch (Exception error) { ui.toast("无法启动同步，请回到前台重试"); }
    }

    private void connectSavedRoute(String mode) {
        connectSavedRoute(mode, android.os.SystemClock.elapsedRealtime() + 65000);
    }

    private void connectSavedRoute(String mode, long deadline) {
        if (host.isSending() || PairingCoordinator.busy()) {
            ui.toast("请等待当前发送或配对结束");
            return;
        }
        try {
            RemoteApi original = host.api();
            JSONObject session = storage.load();
            if (original == null || !ConnectionProfile.matches(session, original.address, original.fingerprint, original.token)) {
                ui.toast("连接已变化，请重新选择线路");
                return;
            }
            if (original.hasActiveUploads()) {
                ui.toast("请等待文件传输完成");
                return;
            }
            int request = ++routeRequest;
            if ("lan".equals(mode)) {
                JSONObject state = host.currentState();
                JSONObject hints = state == null ? null : state.optJSONObject("connectionAddresses");
                List<String> targets = DirectConnection.lanTargets(session, hints);
                if ("lan".equals(NetworkSettings.preferences(activity).getString("networkMode", "lan"))
                        && !targets.contains(original.address)) targets.add(0, original.address);
                ui.toast("正在查找并验证局域网电脑…");
                worker.execute(() -> connectLan(original, targets, request));
                return;
            }
            JSONObject vpn = new SecureSession(activity, mode).load();
            boolean nat = "natpierce".equals(mode);
            if (vpn == null || nat && vpn.optString("target").trim().isEmpty()) {
                if (nat) host.onOpenNatPierce();
                else easyTierDialog();
                return;
            }
            Intent permission = VpnService.prepare(activity);
            if (permission != null) {
                activity.startActivityForResult(permission, nat ? VPN_NAT : VPN_ET);
                return;
            }
            if (nat ? NatPierceVpnService.releasing() : EasyTierVpnService.releasing()) {
                if (android.os.SystemClock.elapsedRealtime() >= deadline) {
                    ui.toast("旧连接释放超时，请稍后重试");
                    return;
                }
                routeHandler.postDelayed(() -> {
                    if (currentRequest(original, request)) connectSavedRoute(mode, deadline);
                }, 250);
                return;
            }
            if (nat) {
                ui.toast("正在通过皎月连连接电脑…");
                NatPierceVpnService.connect(activity);
                if (NatPierceVpnService.verifiedAddress(original.address)) resumeSync();
                return;
            }
            JSONObject profiles = session.optJSONObject("addresses");
            String current = NetworkSettings.preferences(activity).getString("networkMode", "lan");
            String address = profiles == null ? "" : profiles.optString(mode);
            if (mode.equals(current)) address = original.address;
            address = NetworkSettings.easyTierTarget(vpn, address);
            if (address.isEmpty()) {
                easyTierDialog();
                return;
            }
            RemoteApi candidate = new RemoteApi(address, original.fingerprint, original.token);
            NetworkSettings.resumeVpn(activity, mode);
            if (!EasyTierVpnService.running) {
                activity.startForegroundService(new Intent(activity, EasyTierVpnService.class));
            }
            if (mode.equals(current) && candidate.address.equals(original.address)) {
                resumeSync();
            } else {
                ui.toast("正在通过 EasyTier 验证电脑…");
                verifyEasyTierRoute(original, candidate, request, deadline);
            }
        } catch (Exception error) {
            ui.toast(ui.error(error));
        }
    }

    private void resumeSync() {
        activity.startForegroundService(new Intent(activity, SessionService.class)
            .setAction(SessionService.ACTION_RESUME_NETWORK).putExtra("threadId", host.selectedThreadId()));
    }

    private boolean currentRequest(RemoteApi original, int request) {
        return request == routeRequest && host.api() == original && host.isVisible() && !activity.isDestroyed()
            && !host.isSending() && !original.hasActiveUploads() && !PairingCoordinator.busy();
    }

    private void connectLan(RemoteApi original, List<String> targets, int request) {
        RemoteApi candidate;
        try {
            candidate = LanRecovery.find(activity, original, targets.subList(0, Math.min(3,targets.size())), null,
                () -> request == routeRequest && !original.hasActiveUploads() && !PairingCoordinator.busy());
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            return;
        }
        activity.runOnUiThread(() -> {
            if (!currentRequest(original, request)) return;
            if (candidate == null || !LanRecovery.outsideTunnel(candidate.address)) {
                ui.toast("未找到已配对的电脑，请检查 Wi-Fi 或点右侧箭头选择电脑");
                return;
            }
            try {
                NetworkSettings.saveVerified(activity, original, candidate, "lan");
                EasyTierVpnService.disconnect(activity);
                NatPierceVpnService.disconnect(activity);
                original.cancel();
                host.onConnectionSwitched(candidate, MobileState.offline(host.currentState()), "lan");
            } catch (Exception error) { ui.toast(ui.error(error)); }
        });
    }

    private void verifyEasyTierRoute(RemoteApi original, RemoteApi candidate, int request, long deadline) {
        if (request != routeRequest || host.api() != original || activity.isDestroyed() || !host.isVisible()) return;
        if (android.os.SystemClock.elapsedRealtime() >= deadline) {
            ui.toast("EasyTier 连接超时，请检查电脑和组网节点");
            return;
        }
        if (!EasyTierVpnService.isReady()) {
            if (!EasyTierVpnService.running && EasyTierVpnService.status == EasyTierVpnService.Status.ERROR
                    && deadline - android.os.SystemClock.elapsedRealtime() < 64000) {
                ui.toast(EasyTierVpnService.state);
                return;
            }
            routeHandler.postDelayed(
                () -> verifyEasyTierRoute(original, candidate, request, deadline), 200);
            return;
        }
        if (!EasyTierVpnService.ownsAddress(candidate.address)) {
            ui.toast("电脑地址不在当前 EasyTier 子网内");
            return;
        }
        worker.execute(() -> {
            try {
                DirectConnection.verifyEasyTier(candidate);
                activity.runOnUiThread(() -> {
                    if (request != routeRequest || host.api() != original || !host.isVisible() || activity.isDestroyed()
                        || host.isSending() || original.hasActiveUploads() || PairingCoordinator.busy()
                        || !EasyTierVpnService.ownsAddress(candidate.address)) return;
                    try {
                        NetworkSettings.saveVerified(activity, original, candidate, "easytier");
                        host.onConnectionSwitched(candidate, MobileState.offline(host.currentState()), "easytier");
                    } catch (Exception error) { ui.toast(ui.error(error)); }
                });
            } catch (Exception error) {
                activity.runOnUiThread(() -> {
                    if (request != routeRequest || host.api() != original || activity.isDestroyed() || !host.isVisible()) return;
                    if (ReconnectPolicy.retryAfterCooldown(error)) {
                        routeHandler.postDelayed(
                            () -> verifyEasyTierRoute(original, candidate, request, deadline), 1000);
                    } else ui.toast(ConnectionFailure.describe(error));
                });
            }
        });
    }

    private void addNetworkRow(LinearLayout card, String name, boolean current, Runnable open) {
        TextView row = ui.text(name, 15, ui.foreground);
        row.setTextIsSelectable(false);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(ui.dp(12), 0, ui.dp(12), 0);
        row.setBackground(ui.pressable(ui.rounded(current ? ui.surface(52, 52, 52) : Color.TRANSPARENT, 12), 12, false));
        UiIcon arrow = new UiIcon("chevron", ui.muted);
        arrow.setBounds(0, 0, ui.dp(16), ui.dp(16));
        row.setCompoundDrawablesRelative(null, null, arrow, null);
        row.setSelected(current);
        row.setOnClickListener(view -> {
            dismissPopups();
            open.run();
        });
        card.addView(row, new LinearLayout.LayoutParams(-1, ui.dp(48)));
    }

    void connectionSettingsDialog(View anchor) {
        if (host.api() == null) {
            host.onOpenConnectionGuide();
            return;
        }
        if (host.isSending()) {
            ui.toast("请等待当前提交完成");
            return;
        }
        dismissPopups();

        try {
            RemoteApi original = host.api();
            int epoch = host.generation();
            JSONObject saved = storage.load();
            JSONObject addresses = saved == null ? null : saved.optJSONObject("addresses");
            if (addresses == null) addresses = new JSONObject();
            final JSONObject profiles = addresses;
            JSONObject currentState = host.currentState();
            JSONObject advertised = currentState == null ? null : currentState.optJSONObject("connectionAddresses");
            final JSONObject hints = advertised == null ? new JSONObject() : advertised;

            final PopupWindow[] connectionMenu = {null};
            final LinearLayout[] connectionCard = {null};
            LinearLayout form = ui.vertical();
            form.setPadding(ui.dp(20), 0, ui.dp(20), ui.dp(12));

            RadioGroup modes = new RadioGroup(activity);
            RadioButton lan = new RadioButton(activity);
            RadioButton et = new RadioButton(activity);
            RadioButton nat = new RadioButton(activity);
            lan.setId(View.generateViewId());
            et.setId(View.generateViewId());
            nat.setId(View.generateViewId());
            lan.setText("局域网直连 · 同一 Wi-Fi");
            et.setText("EasyTier · 异地组网");
            nat.setText("皎月连 · 异地组网");
            lan.setTextColor(ui.foreground);
            et.setTextColor(ui.foreground);
            nat.setTextColor(ui.foreground);
            modes.addView(lan);
            modes.addView(et);
            modes.addView(nat);
            form.addView(modes);

            TextView hint = ui.text("", 13, ui.muted);
            form.addView(hint);
            EditText address = ui.field("电脑 IP:9443");
            address.setBackground(ui.rounded(ui.surface(46, 46, 46), 14));
            address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
            form.addView(address);

            Button discover = ui.secondaryButton("扫描局域网电脑");
            form.addView(discover);
            discover.setOnClickListener(v -> showLanComputers());
            List<String> remembered = ConnectionHistory.addresses(saved);
            if (!remembered.isEmpty()) {
                TextView history = ui.text("历史局域网地址  ⌄", 13, ui.accent);
                history.setPadding(ui.dp(10), ui.dp(12), 0, ui.dp(8));
                history.setTextIsSelectable(false);
                form.addView(history);
                history.setOnClickListener(view -> {
                    LinearLayout choices = ui.vertical();
                    choices.setPadding(ui.dp(8), ui.dp(8), ui.dp(8), ui.dp(8));
                    choices.setBackground(ui.cardSurface(40, 40, 40, 18));
                    final PopupWindow[] popup = {null};
                    for (String rememberedAddress : remembered) {
                        TextView row = ui.text(rememberedAddress.replace("https://", ""), 14, ui.foreground);
                        row.setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(12));
                        choices.addView(row);
                        row.setOnClickListener(v -> {
                            modes.check(lan.getId());
                            address.setText(rememberedAddress);
                            popup[0].dismiss();
                        });
                    }
                    popup[0] = AnchoredMenu.below(activity, history, choices, ui.dp(280));
                });
            }

            Button etSettings = ui.button("配置 / 连接 EasyTier");
            form.addView(etSettings);
            etSettings.setOnClickListener(v -> easyTierDialog());

            Button natSettings = ui.button("皎月连 · 登录 / 一键连接");
            form.addView(natSettings);
            natSettings.setOnClickListener(v -> host.onOpenNatPierce());

            modes.setOnCheckedChangeListener((group, id) -> {
                String mode = ConnectionModeSelection.selectedMode(id, lan.getId(), et.getId(), nat.getId());
                boolean direct = "lan".equals(mode);
                boolean easyTier = ConnectionModeSelection.usesEasyTierSettings(mode);
                boolean natPierce = ConnectionModeSelection.usesNatPierceSettings(mode);
                String key = mode;
                address.setText(profiles.optString(key, hints.optString(
                    direct ? "lan" : "primary", direct ? "" : original.address
                )));
                address.setVisibility(ConnectionModeSelection.needsAddress(mode) ? View.VISIBLE : View.GONE);
                discover.setVisibility(natPierce ? View.GONE : View.VISIBLE);
                etSettings.setVisibility(easyTier ? View.VISIBLE : View.GONE);
                natSettings.setVisibility(natPierce ? View.VISIBLE : View.GONE);
                hint.setText(direct
                    ? "填写电脑的局域网 IPv4。电脑插件需绑定此地址，或开启额外局域网直连。"
                    : easyTier
                        ? "先连接 EasyTier，再填写电脑虚拟 IP。切换地址仍会校验同一电脑证书及授权。"
                        : "皎月连会在独立页面完成登录、虚拟网络授权和电脑选择。");
                if (connectionMenu[0] != null) {
                    form.post(() -> AnchoredMenu.resize(activity, anchor, connectionCard[0], connectionMenu[0]));
                }
            });
            String savedMode = NetworkSettings.preferences(activity).getString("networkMode", "");
            savedMode = ConnectionModeSelection.savedMode(savedMode);
            modes.check(ConnectionModeSelection.NATPIERCE.equals(savedMode) ? nat.getId()
                : ConnectionModeSelection.EASYTIER.equals(savedMode) ? et.getId() : lan.getId());

            TextView feedback = ui.text("验证成功后才会保存，不需要重新配对同一台电脑。", 12, ui.muted);
            form.addView(feedback);
            ScrollView body = new ScrollView(activity);
            body.addView(form);

            LinearLayout card = ui.vertical();
            card.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(12));
            card.setBackground(ui.cardSurface(35, 35, 35, 24));
            card.addView(ui.text("连接方式", 16, ui.foreground));
            card.addView(body, new LinearLayout.LayoutParams(-1, -2));
            Button verify = ui.button("验证并切换");
            card.addView(verify);

            PopupWindow dialog = AnchoredMenu.show(activity, anchor, card, ui.dp(350), true);
            connectionMenu[0] = dialog;
            connectionCard[0] = card;
            activePopup = dialog;
            dialog.setOnDismissListener(() -> {
                if (activePopup == dialog) activePopup = null;
            });

            verify.setOnClickListener(v -> {
                final String mode = ConnectionModeSelection.selectedMode(
                    modes.getCheckedRadioButtonId(), lan.getId(), et.getId(), nat.getId()
                );
                lockManualRoute();
                if (ConnectionModeSelection.usesNatPierceSettings(mode)) {
                    dialog.dismiss();
                    host.onOpenNatPierce();
                    return;
                }
                final RemoteApi candidate;
                try {
                    candidate = new RemoteApi(MobileState.connectionAddress(address.getText().toString()), original.fingerprint, original.token);
                } catch (Exception e) {
                    feedback.setText(ui.error(e));
                    return;
                }
                verify.setEnabled(false);
                feedback.setText("正在验证电脑身份和连接…");
                worker.execute(() -> {
                    try {
                        DirectConnection.verifySession(candidate::probe);
                        activity.runOnUiThread(() -> {
                            if (activity.isDestroyed() || host.api() != original || host.generation() != epoch || !dialog.isShowing()) return;
                            if (host.isSending() || original.hasActiveUploads() || PairingCoordinator.busy()) {
                                feedback.setText("请等发送、上传或配对结束后再切换");
                                verify.setEnabled(true);
                                return;
                            }
                            try {
                                NetworkSettings.saveVerified(activity, original, candidate, mode);
                                if ("lan".equals(mode)) {
                                    EasyTierVpnService.disconnect(activity);
                                    NatPierceVpnService.disconnect(activity);
                                }
                                original.cancel();
                                host.onConnectionSwitched(candidate, MobileState.offline(host.currentState()), mode);
                                dialog.dismiss();
                                ui.toast("连接方式已切换");
                            } catch (Exception e) {
                                feedback.setText(ui.error(e));
                                verify.setEnabled(true);
                            }
                        });
                    } catch (Exception e) {
                        activity.runOnUiThread(() -> {
                            if (dialog.isShowing()) {
                                feedback.setText("连接未确认：" + ui.error(e));
                                verify.setEnabled(true);
                            }
                        });
                    }
                });
            });
        } catch (Exception e) {
            ui.toast("无法读取连接配置：" + ui.error(e));
        }
    }

    void easyTierDialog() {
        try {
            SecureSession settings = new SecureSession(activity, "easytier");
            JSONObject saved = settings.load();
            if (saved == null) saved = new JSONObject();

            Dialog dialog = ui.fullscreenDialog();
            activeDialog = dialog;
            LinearLayout page = ui.panel(dialog, "EasyTier 组网");
            page.setFocusableInTouchMode(true);
            page.requestFocus();
            if (dialog.getWindow() != null) {
                dialog.getWindow().setSoftInputMode(
                    android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                        | android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                );
            }
            ScrollView settingsScroll = new ScrollView(activity);
            settingsScroll.setClipToPadding(false);
            settingsScroll.setPadding(0, 0, 0, ui.dp(12));
            LinearLayout form = ui.vertical();
            settingsScroll.addView(form);
            page.addView(settingsScroll, new LinearLayout.LayoutParams(-1, 0, 1));

            LinearLayout statusCard = easyTierCard(form, "连接状态");
            TextView networkStatus = ui.text(EasyTierVpnService.state, 16, ui.accent);
            statusCard.addView(networkStatus);
            boolean configured = !saved.optString("name").isEmpty();
            Button scan = ui.secondaryButton("扫码导入");
            if (!configured) form.addView(scan);
            Button edit = ui.secondaryButton("修改网络");

            LinearLayout identityCard = easyTierCard(form, "网络身份");
            identityCard.addView(ui.text("与电脑填写相同的网络名称和密钥。密钥加密保存在本机。", 12, ui.muted));
            EditText name = ui.field("网络名称");
            EditText secret = ui.field("网络密钥");
            EditText cidr = ui.field("手机虚拟 IPv4/前缀");
            EditText peers = ui.field("节点地址，每行一个，例如 tcp://节点IP:11010");
            name.setText(saved.optString("name"));
            secret.setText(saved.optString("secret"));
            boolean automatic = saved.optBoolean("dhcp", !saved.has("cidr"));
            cidr.setText(saved.optString(automatic ? "networkCidr" : "cidr", "192.168.101.1/24"));
            peers.setText(EasyTierProfile.updatedPeers(saved.optString("peers")));
            secret.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            peers.setSingleLine(false);
            peers.setMinLines(2);
            peers.setMaxLines(4);
            easyTierField(identityCard, "网络名称", name);
            easyTierField(identityCard, "网络密钥", secret);

            identityCard.setVisibility(configured ? View.GONE : View.VISIBLE);
            if (configured) {
                statusCard.addView(ui.text(saved.optString("name"), 15, ui.foreground));
                edit.setOnClickListener(v -> {
                    identityCard.setVisibility(View.VISIBLE);
                    edit.setVisibility(View.GONE);
                });
            }
            Button connect = ui.button("一键连接并返回聊天");
            Button disconnect = ui.secondaryButton("断开 EasyTier");
            form.addView(connect);
            form.addView(disconnect);
            if (configured) {
                form.addView(edit);
                form.addView(scan);
            }
            Button more = ui.secondaryButton("高级设置  ▾");
            form.addView(more);
            LinearLayout advanced = ui.vertical();
            form.addView(advanced);
            advanced.setVisibility(View.GONE);
            more.setOnClickListener(v -> {
                boolean expand = advanced.getVisibility() != View.VISIBLE;
                advanced.setVisibility(expand ? View.VISIBLE : View.GONE);
                more.setText(expand ? "收起设置  ▴" : "高级设置  ▾");
            });
            LinearLayout addressCard = easyTierCard(advanced, "虚拟地址与节点");
            Switch dhcp = new Switch(activity);
            dhcp.setText("自动分配手机地址（DHCP）");
            dhcp.setTextColor(ui.foreground);
            dhcp.setChecked(automatic);
            addressCard.addView(dhcp);
            TextView addressLabel = ui.text(dhcp.isChecked() ? "电脑虚拟 IPv4 / 前缀（用于校验子网）" : "手机虚拟 IPv4 / 前缀", 13, ui.muted);
            addressCard.addView(addressLabel);
            addressCard.addView(cidr);
            dhcp.setOnCheckedChangeListener((control, checked) ->
                addressLabel.setText(checked ? "电脑虚拟 IPv4 / 前缀（用于校验子网）" : "手机虚拟 IPv4 / 前缀"));
            addressCard.addView(ui.text("扫码入网默认自动分配。仅路由电脑虚拟子网；关闭 DHCP 时需确保静态手机地址不重复。", 12, ui.muted));
            easyTierField(addressCard, "组网节点 · 每行一个", peers);

            String node = EasyTierProfile.PUBLIC_PEER;
            Button official = ui.secondaryButton("添加公共节点");
            addressCard.addView(official);
            official.setOnClickListener(v -> {
                String current = peers.getText().toString().trim();
                for (String entry : current.split("\\r?\\n")) {
                    if (node.equals(entry.trim())) {
                        ui.toast("已包含公共节点");
                        return;
                    }
                }
                peers.setText(current.isEmpty() ? node : current + "\n" + node);
                ui.toast("已填入，保存后生效");
            });
            addressCard.addView(ui.text("公共节点用于发现和中转，可保留自己的节点。公共节点负载和可用性可能变化。", 12, ui.muted));

            Switch kcpProxy = new Switch(activity);
            kcpProxy.setText("抗丢包传输（KCP）");
            kcpProxy.setTextColor(ui.foreground);
            kcpProxy.setChecked(saved.optBoolean("kcpProxy", true));
            addressCard.addView(kcpProxy);

            EditText computer = ui.field("电脑 EasyTier 虚拟 IP:端口");
            Button direct = addDirectConnection(statusCard, host.currentRoot(), computer);
            statusCard.removeView(computer);
            easyTierField(addressCard, "电脑地址（默认取上方电脑 IP，端口 9443）", computer);
            String targetAddress = saved.optString("computer");
            if (EasyTierVpnService.running && targetAddress.isEmpty() && automatic) {
                targetAddress = cidr.getText().toString().split("/", 2)[0];
            }
            computer.setText(targetAddress);
            if (automatic && computer.getText().toString().isEmpty()) computer.setHint("自动使用电脑虚拟 IP");
            boolean[] pending = {false};
            Button saveOnly = ui.secondaryButton("仅保存配置");
            advanced.addView(saveOnly);
            scan.setOnClickListener(v -> activity.startActivityForResult(new Intent(activity, PairingScanActivity.class), 208));
            easyTierScan = text -> {
                try {
                    PairingInfo info = PairingInfo.parse(text, System.currentTimeMillis());
                    JSONObject et = info.easytier;
                    if (et == null) throw new Exception("请扫描电脑插件的内置 EasyTier 配对码");
                    if (host.api() == null) {
                        ui.showChatDialog(new AlertDialog.Builder(activity).setTitle("加入并配对电脑？")
                            .setMessage(et.getString("name") + "\n" + info.address + "\n" + info.fingerprint)
                            .setNegativeButton("取消", null)
                            .setPositiveButton("加入并配对", (d, w) -> {
                                dialog.dismiss();
                                joinPairingNetwork(info, ui::toast);
                            }));
                        return;
                    }
                    if (!info.fingerprint.equals(host.api().fingerprint)) throw new Exception("电脑证书与当前配对不一致，请从添加电脑入口配对");
                    name.setText(et.getString("name"));
                    secret.setText(et.getString("secret"));
                    dhcp.setChecked(et.optBoolean("dhcp"));
                    cidr.setText(et.getString(dhcp.isChecked() ? "networkCidr" : "cidr"));
                    peers.setText(EasyTierProfile.updatedPeers(et.getString("peers")));
                    computer.setText(new java.net.URI(info.address).getAuthority());
                    identityCard.setVisibility(View.VISIBLE);
                    edit.setVisibility(View.GONE);
                    ui.toast("已导入，点击一键连接并返回聊天");
                } catch (Exception error) {
                    ui.toast(ui.error(error));
                }
            };
            LinearLayout helpCard = easyTierCard(advanced, "使用帮助");
            helpCard.addView(ui.text("在电脑插件启用 EasyTier 和两项免扫码开关。填写相同的网络名称、密钥和节点。开启 DHCP 时，电脑地址可直接从下方虚拟 IPv4 / 前缀读取，默认端口 9443。", 13, ui.muted));
            ui.settingRow(helpCard, "官方使用说明", "打开 EasyTier 快速组网文档 ↗", () -> openEasyTierHelp("https://www.easytier.cn/guide/network/quick-networking.html"));
            ui.settingRow(helpCard, "官方节点说明", "查看共享节点的使用方式 ↗", () -> openEasyTierHelp("https://doc.easytier.cn/guide/network/fast-networking.html"));

            Button licenses = ui.secondaryButton("来源与开源许可");
            helpCard.addView(licenses);
            licenses.setOnClickListener(view -> {
                try (InputStream stream = activity.getAssets().open("easytier-NOTICES.txt")) {
                    ByteArrayOutputStream buffer = new ByteArrayOutputStream();
                    byte[] bytes = new byte[8192];
                    int read;
                    while ((read = stream.read(bytes)) != -1) buffer.write(bytes, 0, read);
                    TextView content = ui.text(
                        "此预览使用 Moonlight V+ 仓库固定提交中的 EasyTier ARM64 原生库，未修改其二进制。\n"
                            + "https://github.com/qiin2333/moonlight-vplus/tree/799f50d6e7bd288cd69fe6df2081c9d9502c45b4\n\n"
                            + "EasyTier 上游：https://github.com/EasyTier/EasyTier\n\n"
                            + buffer.toString("UTF-8"),
                        12,
                        ui.foreground
                    );
                    Dialog licenseDialog = ui.fullscreenDialog();
                    LinearLayout licensePage = ui.panel(licenseDialog, "来源与开源许可");
                    ScrollView notice = new ScrollView(activity);
                    notice.addView(content);
                    licensePage.addView(notice, new LinearLayout.LayoutParams(-1, 0, 1));
                    licenseDialog.show();
                    if (licenseDialog.getWindow() != null) {
                        licenseDialog.getWindow().setBackgroundDrawableResource(android.R.color.transparent);
                        licenseDialog.getWindow().setLayout(-1, -1);
                    }
                } catch (Exception e) {
                    ui.toast("无法读取许可文件");
                }
            });

            View.OnClickListener save = view -> {
                try {
                    if (EasyTierVpnService.running) {
                        throw new Exception("请先断开 EasyTier，再修改配置或重连");
                    }
                    EasyTierProfile profile = new EasyTierProfile(
                        name.getText().toString(),
                        secret.getText().toString(),
                        cidr.getText().toString(),
                        peers.getText().toString(),
                        dhcp.isChecked(),
                        kcpProxy.isChecked()
                    );
                    String target = computer.getText().toString().trim();
                    if (target.isEmpty() && profile.dhcp) target = profile.address;
                    if (target.isEmpty() && view == connect) {
                        if (advanced.getVisibility() == View.GONE) more.performClick();
                        throw new Exception("使用静态地址时，请在高级设置填写电脑地址");
                    }
                    if (!target.isEmpty() && !profile.containsComputer(target)) throw new Exception("电脑地址应在 EasyTier 子网内，且与手机地址不同");
                    computer.setText(target);
                    settings.save(new JSONObject().put("computer", target)
                        .put("name", name.getText().toString())
                        .put("secret", secret.getText().toString())
                        .put(dhcp.isChecked() ? "networkCidr" : "cidr", cidr.getText().toString())
                        .put("dhcp", dhcp.isChecked())
                        .put("kcpProxy", kcpProxy.isChecked())
                        .put("peers", peers.getText().toString()));
                    boolean shouldConnect = view == connect;
                    if (shouldConnect) {
                        lockManualRoute();
                        pending[0] = !target.isEmpty();
                        NetworkSettings.pauseVpn(activity, "natpierce");
                        if (NatPierceVpnService.running) NatPierceVpnService.disconnect(activity);
                        settingsScroll.smoothScrollTo(0, 0);
                        if (Build.VERSION.SDK_INT >= 33
                            && activity.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                            activity.requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 201);
                        } else {
                            prepareEasyTier();
                        }
                    } else {
                        dialog.dismiss();
                        ui.toast("组网配置已加密保存");
                    }
                } catch (Exception e) {
                    ui.toast(ui.error(e));
                }
            };
            connect.setOnClickListener(save);
            saveOnly.setOnClickListener(save);
            disconnect.setOnClickListener(view -> {
                lockManualRoute();
                NetworkSettings.pauseVpn(activity, "easytier");
                if (EasyTierVpnService.running) EasyTierVpnService.disconnect(activity);
                dialog.dismiss();
            });

            Handler updater = new Handler(Looper.getMainLooper());
            Runnable refresh = new Runnable() {
                @Override public void run() {
                    networkStatus.setText(EasyTierVpnService.state);
                    direct.setVisibility(EasyTierVpnService.isReady() ? View.VISIBLE : View.GONE);
                    if (pending[0] && EasyTierVpnService.isReady() && host.isVisible()) {
                        pending[0] = false;
                        direct.performClick();
                    }
                    boolean editable = !EasyTierVpnService.running;
                    for (View input : new View[]{name, secret, cidr, dhcp, kcpProxy, peers, official, connect, saveOnly, scan, edit}) {
                        input.setEnabled(editable);
                        input.setAlpha(editable ? 1f : .45f);
                    }
                    connect.setVisibility(editable ? View.VISIBLE : View.GONE);
                    scan.setVisibility(editable ? View.VISIBLE : View.GONE);
                    edit.setVisibility(editable && identityCard.getVisibility() == View.GONE ? View.VISIBLE : View.GONE);
                    disconnect.setVisibility(editable ? View.GONE : View.VISIBLE);
                    if (dialog.isShowing()) updater.postDelayed(this, 1000);
                }
            };
            easyTierHandler = updater;
            easyTierRefresh = refresh;
            dialog.setOnDismissListener(ignored -> {
                updater.removeCallbacks(refresh);
                easyTierScan = null;
                if (activeDialog == dialog) activeDialog = null;
            });
            dialog.show();
            if (dialog.getWindow() != null) {
                dialog.getWindow().setBackgroundDrawableResource(android.R.color.transparent);
                dialog.getWindow().setLayout(-1, -1);
            }
            updater.post(refresh);
        } catch (Exception e) {
            ui.toast("无法读取组网配置，请重装或检查手机密钥存储");
        }
    }

    private LinearLayout easyTierCard(LinearLayout parent, String title) {
        LinearLayout card = ui.vertical();
        card.setPadding(ui.dp(16), ui.dp(10), ui.dp(16), ui.dp(16));
        card.setBackground(ui.cardSurface(31, 31, 31, 20));
        LinearLayout.LayoutParams spacing = new LinearLayout.LayoutParams(-1, -2);
        spacing.topMargin = ui.dp(12);
        parent.addView(card, spacing);
        TextView heading = ui.text(title, 15, ui.foreground);
        heading.setTypeface(null, android.graphics.Typeface.BOLD);
        heading.setTextIsSelectable(false);
        card.addView(heading);
        return card;
    }

    private void easyTierField(LinearLayout parent, String label, EditText input) {
        TextView heading = ui.text(label, 13, ui.muted);
        heading.setTextIsSelectable(false);
        parent.addView(heading);
        input.setBackground(ui.rounded(ui.surface(43, 43, 43), 12));
        input.setPadding(ui.dp(14), ui.dp(13), ui.dp(14), ui.dp(13));
        parent.addView(input);
        heading.setLabelFor(View.generateViewId());
        input.setId(heading.getLabelFor());
    }

    private void openEasyTierHelp(String url) {
        try {
            activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (android.content.ActivityNotFoundException e) {
            ui.toast("未找到可打开文档的浏览器");
        }
    }

    private void startEasyTier() {
        try {
            activity.startForegroundService(new Intent(activity, EasyTierVpnService.class));
            if (host.api() == null) NetworkSettings.preferences(activity).edit().putString("networkMode", "easytier").apply();
            else activity.startService(new Intent(activity, SessionService.class).setAction(SessionService.ACTION_RESUME_NETWORK));
            ui.toast("正在启动，连接状态会显示在聊天顶部");
        } catch (Exception e) {
            ui.toast("系统未允许启动 VPN 服务，请保持 App 在前台重试");
        }
    }

    void prepareEasyTier() {
        Intent permission = VpnService.prepare(activity);
        if (permission == null) startEasyTier();
        else activity.startActivityForResult(permission, 200);
    }

    boolean handleActivityResult(int request, int result, Intent data) {
        if (request == VPN_NAT || request == VPN_ET) {
            if (result == Activity.RESULT_OK) connectSavedRoute(request == VPN_NAT ? "natpierce" : "easytier");
            else ui.toast("未授予 VPN 权限");
            return true;
        }
        if (request == 208) {
            if (result == Activity.RESULT_OK && data != null && easyTierScan != null) {
                easyTierScan.accept(data.getStringExtra("pairing"));
            }
            return true;
        }
        if (request == 204) {
            if (result == Activity.RESULT_OK && data != null && pairingInput != null) {
                pairingInput.accept(data.getStringExtra("pairing"));
            }
            return true;
        }
        if (request == 205) {
            if (result == Activity.RESULT_OK) PairingCoordinator.start(activity);
            else PairingCoordinator.permissionDenied(activity);
            refreshPairingUi();
            return true;
        }
        if (request == 200) {
            if (result == Activity.RESULT_OK) startEasyTier();
            else ui.toast("未授予 VPN 权限");
            return true;
        }
        return false;
    }
}
