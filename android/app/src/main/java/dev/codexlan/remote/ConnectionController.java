package dev.codexlan.remote;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.net.VpnService;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.DynamicDrawableSpan;
import android.text.style.ImageSpan;
import android.view.Gravity;
import android.view.View;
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

    private LinearLayout pairingProgressCard;
    private TextView pairingProgressText;
    private ProgressBar pairingSpinner;
    private Button pairingContinue, pairingRescan;
    private Runnable pairingRefreshControls;
    private Consumer<String> pairingInput;
    private Consumer<Boolean> switchVpnPermission;
    private PopupWindow activePopup;
    private Dialog activeDialog;
    private Handler easyTierHandler;
    private Runnable easyTierRefresh;

    ConnectionController(Activity activity, UiKit ui, SecureSession storage, ExecutorService worker, Host host) {
        this.activity = activity;
        this.ui = ui;
        this.storage = storage;
        this.worker = worker;
        this.host = host;
    }

    boolean hasPairingUi() {
        return pairingProgressCard != null && pairingProgressCard.getVisibility() == View.VISIBLE;
    }

    String networkModeLabel() {
        String mode = NetworkSettings.preferences(activity).getString("networkMode", "");
        if ("natpierce".equals(mode)) return "皎月连网络  ›";
        if ("lan".equals(mode)) return "局域网直连  ›";
        if ("easytier".equals(mode)) return "EasyTier 网络  ›";
        return "连接方式  ›";
    }

    void dismissPopups() {
        if (activePopup != null) {
            activePopup.dismiss();
            activePopup = null;
        }
        switchVpnPermission = null;
    }

    void close() {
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

        addLanConnection(form, page);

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
                        candidate.token = result.getString("token");
                        JSONObject connection = new JSONObject()
                            .put("address", candidate.address)
                            .put("fingerprint", candidate.fingerprint)
                            .put("token", candidate.token);
                        boolean nat = NatPierceVpnService.ownsAddress(candidate.address);
                        if (nat) {
                            connection.put("addresses", new JSONObject().put("natpierce", candidate.address));
                            NetworkSettings.preferences(activity).edit().putString("networkMode", "natpierce").apply();
                        }
                        storage.save(connection);
                        if (nat) NatPierceVpnService.computerConnected(candidate.address);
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
                    new AlertDialog.Builder(activity)
                        .setTitle("加入 EasyTier 网络？")
                        .setMessage(
                            "网络：" + info.easytier.getString("name")
                                + "\n手机虚拟地址："
                                + (info.easytier.optBoolean("dhcp") ? "自动分配（DHCP）" : info.easytier.getString("cidr"))
                                + "\n\n将导入二维码中的网络参数并启动本 App 的 VPN，再验证电脑证书和配对。已有组网配置将被替换。"
                        )
                        .setNegativeButton("取消", (d, w) -> failed.accept("已取消导入"))
                        .setPositiveButton("确认加入并配对", (d, w) -> joinPairingNetwork(info, failed))
                        .setOnCancelListener(d -> failed.accept("已取消导入"))
                        .show();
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
            footer.setText("正在预览连接引导，当前配对保持不变。");
            Button back = ui.secondaryButton("返回当前对话");
            back.setBackground(ui.rounded(ui.surface(42, 42, 42), 16));
            form.addView(back);
            back.setOnClickListener(v -> host.onLeaveGuide());
        }
    }

    private void addLanConnection(LinearLayout form, LinearLayout page) {
        LinearLayout card = ui.vertical();
        card.setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(16));
        card.setBackground(ui.cardSurface(28, 28, 28, 22));
        LinearLayout.LayoutParams space = new LinearLayout.LayoutParams(-1, -2);
        space.topMargin = ui.dp(14);
        form.addView(card, space);

        card.addView(ui.text("局域网免扫码连接", 18, ui.foreground));
        card.addView(ui.text("手机与电脑连接同一路由器，电脑开启“局域网免扫码连接”后，点击发现的电脑即可连接。首次连接会记住电脑证书。", 13, ui.muted));

        Button discover = ui.button("查找局域网电脑");
        card.addView(discover);
        LinearLayout results = ui.vertical();
        card.addView(results);

        EditText address = ui.field("或输入电脑 IP:端口");
        address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        card.addView(address);

        Button direct = ui.secondaryButton("直接连接（免扫码）");
        card.addView(direct);
        TextView feedback = ui.text("", 13, ui.muted);
        feedback.setVisibility(View.GONE);
        card.addView(feedback);

        final boolean[] connecting = {false};
        Consumer<RemoteApi> connect = candidate -> {
            if (connecting[0]) return;
            if (host.api() != null || PairingCoordinator.busy()) {
                setFeedback(feedback, "请先断开当前连接或等待配对结束");
                direct.setEnabled(true);
                return;
            }
            connecting[0] = true;
            discover.setEnabled(false);
            direct.setEnabled(false);
            setFeedback(feedback, "正在连接电脑…");
            worker.execute(() -> {
                try {
                    JSONObject info = candidate.call("GET", "/v1/info", null, null);
                    if (!info.optBoolean("lanNoPair")) {
                        throw new Exception("请在电脑端开启“局域网免扫码连接”，并确认处于同一子网");
                    }
                    if (Thread.currentThread().isInterrupted()) return;
                    JSONObject result = candidate.call(
                        "POST",
                        "/v1/lan-connect",
                        new JSONObject().put("name", Build.MODEL),
                        null
                    );
                    candidate.token = result.getString("token");
                    String mode = NatPierceVpnService.ownsAddress(candidate.address) ? "natpierce" : "lan";
                    storage.save(new JSONObject()
                        .put("address", candidate.address)
                        .put("fingerprint", candidate.fingerprint)
                        .put("token", candidate.token)
                        .put("addresses", new JSONObject().put(mode, candidate.address)));
                    NatPierceVpnService.computerConnected(candidate.address);
                    activity.runOnUiThread(() -> {
                        if (activity.isDestroyed()) return;
                        NetworkSettings.preferences(activity).edit().putString("networkMode", mode).apply();
                        PairingCoordinator.discard(activity);
                        pairingInput = null;
                        if ("lan".equals(mode) && EasyTierVpnService.running) {
                            EasyTierVpnService.disconnect(activity);
                        }
                        host.onPaired(candidate);
                    });
                } catch (Exception error) {
                    activity.runOnUiThread(() -> {
                        connecting[0] = false;
                        if (activity.isDestroyed() || host.currentRoot() != page) return;
                        discover.setEnabled(true);
                        direct.setEnabled(true);
                        setFeedback(feedback, "连接失败：" + ui.error(error));
                    });
                }
            });
        };

        discover.setOnClickListener(v -> {
            discover.setEnabled(false);
            setFeedback(feedback, "正在查找同一局域网的电脑…");
            results.removeAllViews();
            worker.execute(() -> {
                try {
                    List<JSONObject> computers = LanDiscovery.find();
                    activity.runOnUiThread(() -> {
                        if (activity.isDestroyed() || host.currentRoot() != page) return;
                        discover.setEnabled(true);
                        setFeedback(feedback, computers.isEmpty()
                            ? "未发现电脑。确认电脑端已开启免扫码连接；也可输入电脑 IP 直接连接。"
                            : "点击电脑即可连接，无需配对码。");
                        for (JSONObject computer : computers) {
                            Button item = ui.button(computer.optString("deviceName", "Codex 电脑") + "\n" + computer.optString("address"));
                            results.addView(item);
                            item.setOnClickListener(w -> {
                                try {
                                    connect.accept(new RemoteApi(computer.getString("address"), computer.getString("fingerprint"), null));
                                } catch (Exception error) {
                                    setFeedback(feedback, ui.error(error));
                                }
                            });
                        }
                    });
                } catch (Exception error) {
                    activity.runOnUiThread(() -> {
                        if (activity.isDestroyed() || host.currentRoot() != page) return;
                        discover.setEnabled(true);
                        setFeedback(feedback, ui.error(error));
                    });
                }
            });
        });

        direct.setOnClickListener(v -> {
            if (host.api() != null || PairingCoordinator.busy() || connecting[0]) return;
            String selectedAddress = address.getText().toString();
            direct.setEnabled(false);
            setFeedback(feedback, "正在读取所选电脑的身份…");
            worker.execute(() -> {
                try {
                    RemoteApi candidate = LanDiscovery.candidate(selectedAddress);
                    activity.runOnUiThread(() -> {
                        if (!activity.isDestroyed() && host.currentRoot() == page) {
                            connect.accept(candidate);
                        }
                    });
                } catch (Exception error) {
                    activity.runOnUiThread(() -> {
                        if (activity.isDestroyed() || host.currentRoot() != page) return;
                        direct.setEnabled(true);
                        setFeedback(feedback, ui.error(error));
                    });
                }
            });
        });

        if (host.api() != null) {
            discover.setEnabled(false);
            direct.setEnabled(false);
        }
    }

    private static void setFeedback(TextView view, String message) {
        String text = message == null ? "" : message;
        view.setText(text);
        view.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void joinPairingNetwork(PairingInfo info, Consumer<String> failed) {
        try {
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

        final RemoteApi original = host.api();
        final int epoch = host.generation();
        try {
            JSONObject saved = storage.load();
            JSONObject profiles = saved == null ? null : saved.optJSONObject("addresses");
            if (profiles == null) profiles = new JSONObject();
            final JSONObject addresses = profiles;
            JSONObject currentState = host.currentState();
            JSONObject advertised = currentState == null ? null : currentState.optJSONObject("connectionAddresses");
            final JSONObject hints = advertised == null ? new JSONObject() : advertised;
            String previous = NetworkSettings.preferences(activity).getString("networkMode", "lan");

            LinearLayout card = ui.vertical();
            card.setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(10));
            card.setBackground(ui.cardSurface(40, 40, 40, 22));
            TextView title = ui.text("连接方式", 12, ui.muted);
            title.setPadding(ui.dp(10), ui.dp(4), ui.dp(10), ui.dp(6));
            card.addView(title);

            final PopupWindow[] menu = {null};
            final boolean[] busy = {false};
            final boolean[] startedEt = {false};
            Runnable cleanup = () -> {
                if (startedEt[0] && host.api() == original && "lan".equals(previous)) {
                    EasyTierVpnService.disconnect(activity);
                    startedEt[0] = false;
                }
            };
            TextView feedback = ui.text("", 12, ui.muted);
            feedback.setPadding(ui.dp(10), ui.dp(4), ui.dp(10), ui.dp(6));
            feedback.setVisibility(View.GONE);

            for (String mode : new String[]{"lan", "easytier"}) {
                boolean direct = "lan".equals(mode);
                TextView row = ui.text((direct ? "局域网直连" : "EasyTier 网络") + (previous.equals(mode) ? "    ✓" : ""), 15, ui.foreground);
                row.setTextIsSelectable(false);
                row.setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(12));
                row.setBackground(ui.pressable(ui.rounded(previous.equals(mode) ? ui.surface(52, 52, 52) : Color.TRANSPARENT, 12), 12, false));
                card.addView(row, new LinearLayout.LayoutParams(-1, ui.dp(48)));
                row.setOnClickListener(v -> {
                    if (busy[0]) return;
                    String address = addresses.optString(mode, hints.optString(direct ? "lan" : "primary", previous.equals(mode) ? original.address : ""));
                    if (address.isEmpty()) {
                        ui.toast("请先在设置 → 连接方式中配置电脑地址");
                        return;
                    }
                    final RemoteApi candidate;
                    try {
                        candidate = new RemoteApi(MobileState.connectionAddress(address), original.fingerprint, original.token);
                    } catch (Exception e) {
                        ui.toast("请在设置中检查电脑地址");
                        return;
                    }
                    busy[0] = true;
                    feedback.setVisibility(View.VISIBLE);
                    feedback.setText("正在验证连接…");
                    AnchoredMenu.resize(activity, anchor, card, menu[0]);

                    Runnable verify = () -> {
                        if (!direct && !EasyTierVpnService.running) {
                            try {
                                startedEt[0] = true;
                                activity.startForegroundService(new Intent(activity, EasyTierVpnService.class));
                            } catch (Exception e) {
                                busy[0] = false;
                                feedback.setText("无法启动组网，请在设置中检查 EasyTier");
                                return;
                            }
                        }
                        worker.execute(() -> {
                            try {
                                if (!direct) {
                                    long until = SystemClock.uptimeMillis() + 20000;
                                    while (!EasyTierVpnService.isReady() && SystemClock.uptimeMillis() < until) {
                                        Thread.sleep(200);
                                    }
                                    if (!EasyTierVpnService.isReady()) {
                                        throw new Exception("EasyTier 未就绪，请在设置中检查组网");
                                    }
                                }
                                JSONObject verified = candidate.call("GET", "/v1/state", null, null);
                                activity.runOnUiThread(() -> {
                                    if (activity.isDestroyed() || host.api() != original || host.generation() != epoch || !menu[0].isShowing()) return;
                                    try {
                                        JSONObject connection = storage.load();
                                        if (connection == null) throw new Exception("配对信息已清除");
                                        addresses.put(previous, original.address).put(mode, candidate.address);
                                        connection.put("address", candidate.address).put("addresses", addresses);
                                        storage.save(ConnectionHistory.remember(connection, candidate.address, mode));
                                        if (direct) {
                                            EasyTierVpnService.disconnect(activity);
                                            NatPierceVpnService.disconnect(activity);
                                        }
                                        original.cancel();
                                        NetworkSettings.preferences(activity).edit().putString("networkMode", mode).apply();
                                        verified.put("online", true);
                                        host.onConnectionSwitched(candidate, verified, mode);
                                        menu[0].dismiss();
                                    } catch (Exception e) {
                                        busy[0] = false;
                                        feedback.setText("切换未确认，请重试");
                                    }
                                });
                            } catch (Exception e) {
                                activity.runOnUiThread(() -> {
                                    cleanup.run();
                                    if (menu[0].isShowing()) {
                                        busy[0] = false;
                                        feedback.setText("连接未确认，请在设置中检查网络和地址");
                                    }
                                });
                            }
                        });
                    };

                    if (!direct && !EasyTierVpnService.running) {
                        try {
                            if (new SecureSession(activity, "easytier").load() == null) {
                                busy[0] = false;
                                feedback.setText("请先在设置 → EasyTier 组网中保存配置");
                                return;
                            }
                            Intent permission = VpnService.prepare(activity);
                            if (permission != null) {
                                switchVpnPermission = allowed -> {
                                    if (allowed && menu[0].isShowing()) verify.run();
                                    else {
                                        busy[0] = false;
                                        feedback.setText("未授予 VPN 权限");
                                    }
                                };
                                activity.startActivityForResult(permission, 202);
                                return;
                            }
                        } catch (Exception e) {
                            busy[0] = false;
                            feedback.setText("无法读取组网配置，请在设置中检查");
                            return;
                        }
                    }
                    verify.run();
                });
            }

            TextView nat = ui.text("皎月连网络  ›", 15, ui.foreground);
            nat.setTextIsSelectable(false);
            nat.setBackground(ui.pressable(ui.rounded(Color.TRANSPARENT, 12), 12, false));
            nat.setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(12));
            card.addView(nat);
            nat.setOnClickListener(v -> {
                menu[0].dismiss();
                host.onOpenNatPierce();
            });
            card.addView(feedback);
            menu[0] = AnchoredMenu.show(activity, anchor, card, ui.dp(240), false);
            activePopup = menu[0];
            menu[0].setOnDismissListener(() -> {
                if (activePopup == menu[0]) activePopup = null;
                switchVpnPermission = null;
                cleanup.run();
            });
        } catch (Exception e) {
            ui.toast("无法读取连接方式");
        }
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
            lan.setId(View.generateViewId());
            et.setId(View.generateViewId());
            lan.setText("局域网直连 · 同一 Wi-Fi");
            et.setText("EasyTier · 异地组网");
            lan.setTextColor(ui.foreground);
            et.setTextColor(ui.foreground);
            modes.addView(lan);
            modes.addView(et);
            form.addView(modes);

            TextView hint = ui.text("", 13, ui.muted);
            form.addView(hint);
            EditText address = ui.field("电脑 IP:9443");
            address.setBackground(ui.rounded(ui.surface(46, 46, 46), 14));
            address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
            form.addView(address);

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
                boolean direct = id == lan.getId();
                String key = direct ? "lan" : "easytier";
                address.setText(profiles.optString(key, hints.optString(direct ? "lan" : "primary", direct ? "" : original.address)));
                etSettings.setVisibility(direct ? View.GONE : View.VISIBLE);
                hint.setText(direct
                    ? "填写电脑的局域网 IPv4。电脑插件需绑定此地址，或开启额外局域网直连。"
                    : "先连接 EasyTier，再填写电脑虚拟 IP。切换地址仍会校验同一电脑证书及授权。");
                if (connectionMenu[0] != null) {
                    form.post(() -> AnchoredMenu.resize(activity, anchor, connectionCard[0], connectionMenu[0]));
                }
            });
            modes.check("easytier".equals(NetworkSettings.preferences(activity).getString("networkMode", "")) ? et.getId() : lan.getId());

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
                final String mode = modes.getCheckedRadioButtonId() == lan.getId() ? "lan" : "easytier";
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
                        JSONObject verified = candidate.call("GET", "/v1/state", null, null);
                        activity.runOnUiThread(() -> {
                            if (activity.isDestroyed() || host.api() != original || host.generation() != epoch || !dialog.isShowing()) return;
                            try {
                                JSONObject connection = storage.load();
                                if (connection == null) throw new Exception("配对信息已清除");
                                String previous = NetworkSettings.preferences(activity).getString("networkMode", "");
                                if (!previous.isEmpty()) profiles.put(previous, original.address);
                                profiles.put(mode, candidate.address);
                                connection.put("address", candidate.address).put("addresses", profiles);
                                storage.save(ConnectionHistory.remember(connection, candidate.address, mode));
                                if ("lan".equals(mode)) {
                                    EasyTierVpnService.disconnect(activity);
                                    NatPierceVpnService.disconnect(activity);
                                }
                                original.cancel();
                                NetworkSettings.preferences(activity).edit().putString("networkMode", mode).apply();
                                verified.put("online", true);
                                host.onConnectionSwitched(candidate, verified, mode);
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
            statusCard.addView(ui.text("通过虚拟网络连接电脑，首次启动需允许 Android VPN。", 13, ui.muted));

            LinearLayout identityCard = easyTierCard(form, "网络身份");
            identityCard.addView(ui.text("与电脑填写相同的网络名称和密钥。密钥加密保存在本机。", 12, ui.muted));
            EditText name = ui.field("网络名称");
            EditText secret = ui.field("网络密钥");
            EditText cidr = ui.field("手机虚拟 IPv4/前缀");
            EditText peers = ui.field("节点地址，每行一个，例如 tcp://节点IP:11010");
            name.setText(saved.optString("name"));
            secret.setText(saved.optString("secret"));
            cidr.setText(saved.optString(saved.optBoolean("dhcp") ? "networkCidr" : "cidr"));
            peers.setText(saved.optString("peers"));
            secret.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            peers.setSingleLine(false);
            peers.setMinLines(2);
            peers.setMaxLines(4);
            easyTierField(identityCard, "网络名称", name);
            easyTierField(identityCard, "网络密钥", secret);

            LinearLayout addressCard = easyTierCard(form, "虚拟地址与节点");
            Switch dhcp = new Switch(activity);
            dhcp.setText("自动分配手机地址（DHCP）");
            dhcp.setTextColor(ui.foreground);
            dhcp.setChecked(saved.optBoolean("dhcp"));
            addressCard.addView(dhcp);
            TextView addressLabel = ui.text(dhcp.isChecked() ? "电脑虚拟 IPv4 / 前缀（用于校验子网）" : "手机虚拟 IPv4 / 前缀", 13, ui.muted);
            addressCard.addView(addressLabel);
            addressCard.addView(cidr);
            dhcp.setOnCheckedChangeListener((control, checked) ->
                addressLabel.setText(checked ? "电脑虚拟 IPv4 / 前缀（用于校验子网）" : "手机虚拟 IPv4 / 前缀"));
            addressCard.addView(ui.text("扫码入网默认自动分配。仅路由电脑虚拟子网；关闭 DHCP 时需确保静态手机地址不重复。", 12, ui.muted));
            easyTierField(addressCard, "组网节点 · 每行一个", peers);

            Button official = ui.secondaryButton("添加官方公共节点");
            addressCard.addView(official);
            official.setOnClickListener(v -> {
                String node = "tcp://public.easytier.cn:11010";
                String current = peers.getText().toString().trim();
                for (String entry : current.split("\\r?\\n")) {
                    if (node.equals(entry.trim())) {
                        ui.toast("已包含官方公共节点");
                        return;
                    }
                }
                peers.setText(current.isEmpty() ? node : current + "\n" + node);
                ui.toast("已填入，保存后生效");
            });
            addressCard.addView(ui.text("公共节点用于发现和中转，可保留自己的节点。公共节点负载和可用性可能变化。", 12, ui.muted));

            Button connect = ui.button("保存并连接");
            Button saveOnly = ui.secondaryButton("仅保存配置");
            Button disconnect = ui.secondaryButton("断开 EasyTier");
            form.addView(connect);
            form.addView(saveOnly);
            form.addView(disconnect);

            LinearLayout helpCard = easyTierCard(form, "使用帮助");
            helpCard.addView(ui.text("1. 手机与电脑使用相同的网络名称、密钥和可达节点。\n2. 启用 DHCP 自动分配手机地址，再保存并连接。\n3. 返回主页选择 EasyTier，通过电脑虚拟 IP 连接。", 13, ui.muted));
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
                    new EasyTierProfile(
                        name.getText().toString(),
                        secret.getText().toString(),
                        cidr.getText().toString(),
                        peers.getText().toString(),
                        dhcp.isChecked()
                    );
                    settings.save(new JSONObject()
                        .put("name", name.getText().toString())
                        .put("secret", secret.getText().toString())
                        .put(dhcp.isChecked() ? "networkCidr" : "cidr", cidr.getText().toString())
                        .put("dhcp", dhcp.isChecked())
                        .put("peers", peers.getText().toString()));
                    boolean shouldConnect = view == connect;
                    dialog.dismiss();
                    if (shouldConnect) {
                        if (Build.VERSION.SDK_INT >= 33
                            && activity.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                            activity.requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 201);
                        } else {
                            prepareEasyTier();
                        }
                    } else {
                        ui.toast("组网配置已加密保存");
                    }
                } catch (Exception e) {
                    ui.toast(ui.error(e));
                }
            };
            connect.setOnClickListener(save);
            saveOnly.setOnClickListener(save);
            disconnect.setOnClickListener(view -> {
                if (EasyTierVpnService.running) EasyTierVpnService.disconnect(activity);
                dialog.dismiss();
            });

            Handler updater = new Handler(Looper.getMainLooper());
            Runnable refresh = new Runnable() {
                @Override public void run() {
                    networkStatus.setText(EasyTierVpnService.state);
                    boolean editable = !EasyTierVpnService.running;
                    for (View input : new View[]{name, secret, cidr, dhcp, peers, official, connect, saveOnly}) {
                        input.setEnabled(editable);
                        input.setAlpha(editable ? 1f : .45f);
                    }
                    disconnect.setVisibility(editable ? View.GONE : View.VISIBLE);
                    if (dialog.isShowing()) updater.postDelayed(this, 1000);
                }
            };
            easyTierHandler = updater;
            easyTierRefresh = refresh;
            dialog.setOnDismissListener(ignored -> {
                updater.removeCallbacks(refresh);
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
            NetworkSettings.preferences(activity).edit().putString("networkMode", "easytier").apply();
            ui.toast("正在启动，请在 EasyTier 设置中查看状态");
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
        if (request == 202) {
            Consumer<Boolean> callback = switchVpnPermission;
            switchVpnPermission = null;
            if (callback != null) callback.accept(result == Activity.RESULT_OK);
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
