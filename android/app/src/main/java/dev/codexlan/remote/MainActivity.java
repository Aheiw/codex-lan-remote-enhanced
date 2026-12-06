package dev.codexlan.remote;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.AbsListView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONObject;

public final class MainActivity extends Activity {
    private final ExecutorService worker = Executors.newFixedThreadPool(3);
    private final ChatFiles chatFiles = new ChatFiles(this);
    private AppUpdates appUpdates;
    private UiPalette palette;
    private UiKit ui;
    private SecureSession storage;
    private RemoteApi api;
    private volatile int generation;
    private boolean visible;
    private boolean connectionGuideVisible;

    private ConnectionController connection;
    private ModelPickerController modelPicker;
    private SettingsDialogs settingsDialogs;
    private ApprovalAndQuestionUi approvalAndQuestionUi;

    private LaunchAnimationView launchAnimation;
    private LinearLayout root;
    private TextView status, sendStatus, usageStrip;
    private UsageRingsView usageRings;
    private TextView usageBadge;
    private GradientDrawable connectionDot;
    private PopupWindow usagePopup;
    private TextView usageSummary, usageUpdated;
    private LinearLayout usageBreakdown;
    private EditText composer;
    private ComposeAttachments attachments;
    private Button addAttachment;
    private Button send;
    private String lastSendVisualKey = "";

    private SpeechInput speechInput;
    private VoiceModels voiceModels;
    private boolean voiceUpdating;
    private String voiceStatus = "";
    private String voiceChat = "", voiceComputer = "";

    private TextView modelChoice, latestJump;
    private ConversationRail jumpRail;
    private PopupWindow railPreview;
    private TextView railPreviewTitle, railPreviewPrompt, railPreviewReply;
    private String railChat = "", railPreviewContent = "";

    private final Set<String> expandedTools = new HashSet<>();
    private final Map<String, String> drafts = new HashMap<>();
    private final SentMessages sentMessages = new SentMessages();
    private JSONObject currentThread;
    private TranscriptListView scroll;
    private InlineQuestionsView questionArea;
    private LinearLayout questionContent;
    private String questionSignature = "", questionChat = "";
    private ChatAdapter chatAdapter;

    private final ExecutorService renderWorker = Executors.newSingleThreadExecutor();
    private final Handler renderHandler = new Handler(Looper.getMainLooper());
    private int renderRevision;
    private final RenderGate renderGate = new RenderGate();
    private boolean listScrolling;
    private List<ChatRows.Row> deferredRows;
    private int deferredFirst, deferredTop;
    private final Runnable flushRows = this::flushRowsWhenStill;
    private String displayedChat = "";

    private final CommandTracker commands = new CommandTracker();
    private final Map<String, RemoteApi> commandChannels = new HashMap<>();
    private final SimpleDateFormat usageResetFormat = new SimpleDateFormat("M月d日 HH:mm", Locale.CHINA);
    private final SimpleDateFormat usageTimeFormat = new SimpleDateFormat("HH:mm", Locale.CHINA);
    private JSONObject currentState;
    private String selectedThreadId = "";
    private Button selectChat;
    private TextView queueChip;
    private TextView sendModeChoice;
    private boolean restoreVpnPermission, networkRestoreAttempted;
    private boolean creatingChat;

    void saveVisual(String name, String base64) {
        chatFiles.saveGenerated(name, base64);
    }

    void openRemoteImage(String url) {
        chatFiles.remoteImage(url);
    }

    private boolean isSending() {
        return commands.pending(selectedThreadId);
    }

    private final Runnable prepareRows = () -> {
        final JSONObject thread = currentThread;
        final int revision = renderRevision;
        if (thread == null || isDestroyed() || !renderGate.begin()) return;
        final ChatAdapter page = chatAdapter;
        final String chat = thread.optString("id");
        renderWorker.execute(() -> {
            try {
                List<ChatRows.Row> rows = ChatRows.build(sentMessages.project(thread));
                runOnUiThread(() -> {
                    boolean samePage = !isDestroyed()
                        && page == chatAdapter
                        && currentThread != null
                        && chat.equals(currentThread.optString("id"));
                    // Apply a completed same-chat result even if a newer snapshot is
                    // pending. Otherwise a busy stream can starve the UI forever.
                    if (renderGate.complete(revision, samePage)) {
                        if (listScrolling && chat.equals(displayedChat)) {
                            deferRows(rows);
                        } else {
                            listScrolling = false;
                            deferredRows = null;
                            renderHandler.removeCallbacks(flushRows);
                            applyRows(rows);
                        }
                    }
                    if (renderRevision > revision) scheduleRows();
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    renderGate.failed();
                    if (isDestroyed()) return;
                    if (revision == renderRevision) ui.toast("聊天显示失败：" + ui.error(e));
                    else scheduleRows();
                });
            }
        });
    };

    private final Runnable themeClock = new Runnable() {
        @Override public void run() {
            if (!visible) return;
            if (palette != null && new UiPalette(MainActivity.this).dark != palette.dark) {
                recreate();
                return;
            }
            renderHandler.postDelayed(this, 60000);
        }
    };

    private final BroadcastReceiver updates = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (PairingCoordinator.UPDATE.equals(intent.getAction())) {
                connection.refreshPairingUi();
                return;
            }
            if (SessionService.USAGE_UPDATE.equals(intent.getAction())) {
                updateUsageIndicator();
                return;
            }
            reloadNetworkConnection();
            if (connectionGuideVisible) return;
            if (api == null || SessionService.latest == null || !api.fingerprint.equals(SessionService.latest.optString("computer"))) return;
            try {
                render(SessionService.latest);
            } catch (Exception error) {
                status.setText("同步显示失败：" + error.getMessage());
            }
        }
    };

    @Override public void onCreate(Bundle state) {
        palette = UiPalette.of(this);
        setTheme(palette.dark ? R.style.AppTheme : R.style.AppThemeLight);
        super.onCreate(state);
        ui = new UiKit(this, palette);
        appUpdates = new AppUpdates(this, () -> api);
        getWindow().setStatusBarColor(ui.background);
        getWindow().setNavigationBarColor(ui.background);
        getWindow().getDecorView().setSystemUiVisibility(
            palette.dark ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        );

        storage = new SecureSession(this);
        try {
            JSONObject saved = storage.load();
            if (saved != null) {
                api = new RemoteApi(saved.getString("address"), saved.getString("fingerprint"), saved.getString("token"));
            }
        } catch (Exception e) {
            storage.clear();
        }

        String launchThread = getIntent().getStringExtra("threadId");
        selectedThreadId = launchThread == null
            ? (api == null ? "" : getPreferences(MODE_PRIVATE).getString("selected:" + api.fingerprint, ""))
            : launchThread;

        attachments = new ComposeAttachments(this, () -> api, () -> selectedThreadId, () -> {
            if (composer != null) setButtons(currentThread != null && currentThread.optBoolean("ready"));
        });

        initControllers();

        if (state != null) {
            selectedThreadId = state.getString("selectedChat", selectedThreadId);
            ArrayList<String> ids = state.getStringArrayList("draftIds");
            ArrayList<String> values = state.getStringArrayList("draftValues");
            if (ids != null && values != null) {
                for (int i = 0; i < Math.min(ids.size(), values.size()); i++) {
                    drafts.put(ids.get(i), values.get(i));
                }
            }
        }
        if (api == null || (state != null && state.getBoolean("connectionGuideVisible", false) && !state.getBoolean("pairingInProgress", false))) {
            connectionPage();
        } else {
            chatPage();
        }
        if (state == null) {
            showLaunchAnimation();
            appUpdates.launch();
        }
    }

    private void initControllers() {
        connection = new ConnectionController(this, ui, storage, worker, new ConnectionController.Host() {
            @Override public RemoteApi api() { return api; }
            @Override public int generation() { return generation; }
            @Override public JSONObject currentState() { return currentState; }
            @Override public String selectedThreadId() { return selectedThreadId; }
            @Override public boolean isSending() { return MainActivity.this.isSending(); }
            @Override public boolean isVisible() { return visible; }
            @Override public boolean isGuideVisible() { return connectionGuideVisible; }
            @Override public LinearLayout currentRoot() { return root; }
            @Override public void onPaired(RemoteApi client) {
                api = client;
                selectedThreadId = "";
                currentState = null;
                chatPage();
                if (visible) beginPolling();
            }
            @Override public void onConnectionSwitched(RemoteApi candidate, JSONObject verified, String mode) throws Exception {
                api = candidate;
                generation++;
                render(verified);
                Intent intent = new Intent(MainActivity.this, SessionService.class)
                    .setAction("switch-address")
                    .putExtra("networkMode", mode);
                if (!selectedThreadId.isEmpty()) intent.putExtra("threadId", selectedThreadId);
                startForegroundService(intent);
            }
            @Override public void onLeaveGuide() { leaveConnectionGuide(); }
            @Override public void onOpenConnectionGuide() { connectionPage(); }
            @Override public void onOpenNatPierce() { openNatPierce(); }
            @Override public void onRenderState(JSONObject state) {
                try { render(state); } catch (Exception ignored) {}
            }
        });

        modelPicker = new ModelPickerController(this, ui, worker, new ModelPickerController.Host() {
            @Override public RemoteApi api() { return api; }
            @Override public int generation() { return generation; }
            @Override public JSONObject currentState() { return currentState; }
            @Override public JSONObject currentThread() { return currentThread; }
            @Override public String selectedThreadId() { return selectedThreadId; }
            @Override public boolean isSending() { return MainActivity.this.isSending(); }
            @Override public TextView anchor() { return modelChoice; }
            @Override public void sendCommand(JSONObject payload, Runnable confirmed, Runnable failed) {
                command(payload, false, confirmed, failed);
            }
        });

        settingsDialogs = new SettingsDialogs(this, ui, new SettingsDialogs.Host() {
            @Override public RemoteApi api() { return api; }
            @Override public ConnectionController connection() { return connection; }
            @Override public AppUpdates appUpdates() { return appUpdates; }
            @Override public void onPollNow() { beginPolling(true); }
            @Override public void onOpenGuide() { connectionPage(); }
            @Override public void onOpenNatPierce() { openNatPierce(); }
            @Override public void onOpenEasyTier() { connection.easyTierDialog(); }
            @Override public void onOpenVoiceModels() { openVoiceModels(false); }
            @Override public void onClearPairing() {
                generation++;
                if (api != null) api.cancel();
                stopService(new Intent(MainActivity.this, SessionService.class));
                SessionService.latest = null;
                api = null;
                currentState = null;
                selectedThreadId = "";
                drafts.clear();
                storage.clear();
                connectionPage();
            }
        });

        approvalAndQuestionUi = new ApprovalAndQuestionUi(this, ui, new ApprovalAndQuestionUi.Host() {
            @Override public RemoteApi api() { return api; }
            @Override public int generation() { return generation; }
            @Override public String selectedThreadId() { return selectedThreadId; }
            @Override public boolean isSending() { return MainActivity.this.isSending(); }
            @Override public void sendCommand(JSONObject payload) { command(payload, false); }
            @Override public void onQuestionDismissed() {
                try { render(currentState); } catch (Exception ignored) {}
            }
        });
    }

    private void base(String title, String subtitle) {
        RichMessageView.release(this);
        if (chatAdapter != null) chatAdapter.clearRichCache();
        root = ui.vertical();
        root.setBackgroundColor(ui.background);
        root.setPadding(ui.dp(20), ui.dp(14), ui.dp(20), ui.dp(10));
        root.setFocusableInTouchMode(true);
        root.requestFocus();
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(
                    android.view.WindowInsets.Type.systemBars() | android.view.WindowInsets.Type.ime()
                );
                view.setPadding(ui.dp(20) + bars.left, ui.dp(10) + bars.top, ui.dp(20) + bars.right, ui.dp(10) + bars.bottom);
            }
            return insets;
        });
        setContentView(root);
        if (!title.isEmpty()) {
            LinearLayout titleBar = new LinearLayout(this);
            titleBar.setGravity(Gravity.CENTER_VERTICAL);
            TextView heading = ui.text(title, 25, ui.foreground);
            heading.setTypeface(null, Typeface.BOLD);
            heading.setTextIsSelectable(false);
            heading.setPadding(0, ui.dp(4), ui.dp(8), ui.dp(2));
            titleBar.addView(heading, new LinearLayout.LayoutParams(0, -2, 1));
            Button settings = ui.icon("settings", "设置", false);
            titleBar.addView(settings, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
            settings.setOnClickListener(v -> settingsDialogs.openSettings());
            root.addView(titleBar);
        }
        if (!subtitle.isEmpty()) {
            TextView sub = ui.text(subtitle, 13, ui.muted);
            sub.setPadding(0, ui.dp(2), 0, ui.dp(6));
            root.addView(sub);
        }
    }

    private void connectionPage() {
        connectionGuideVisible = true;
        base("连接你的电脑", "局域网免扫码连接，从手机继续电脑上的工作");
        connection.buildGuide(root);
    }

    private void leaveConnectionGuide() {
        connectionGuideVisible = false;
        chatPage();
        try {
            if (SessionService.latest != null) render(SessionService.latest);
        } catch (Exception ignored) {}
        beginPolling();
    }

    @Override public void onBackPressed() {
        if (connectionGuideVisible && api != null) {
            leaveConnectionGuide();
            return;
        }
        super.onBackPressed();
    }

    private void openNatPierce() {
        startActivity(new Intent(this, NatPierceActivity.class));
    }

    private void showLaunchAnimation() {
        if (isFinishing() || isDestroyed() || !android.animation.ValueAnimator.areAnimatorsEnabled()) return;
        ViewGroup decor = (ViewGroup) getWindow().getDecorView();
        if (launchAnimation != null && launchAnimation.getParent() != null) return;
        launchAnimation = new LaunchAnimationView(this);
        decor.addView(launchAnimation, new ViewGroup.LayoutParams(-1, -1));
        LaunchAnimationView current = launchAnimation;
        current.play(() -> {
            if (current.getParent() instanceof ViewGroup) {
                ((ViewGroup) current.getParent()).removeView(current);
            }
            if (launchAnimation == current) launchAnimation = null;
        });
    }

    private void chatPage() {
        connectionGuideVisible = false;
        currentThread = null;
        lastSendVisualKey = "";
        base("", "");
        root.removeAllViews();

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        Button menu = ui.icon("menu", "会话列表", false);
        header.addView(menu, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
        menu.setOnClickListener(v -> chooseChat());

        LinearLayout heading = ui.vertical();
        selectChat = new Button(this);
        selectChat.setText("Codex");
        selectChat.setTextColor(ui.foreground);
        selectChat.setTextSize(18);
        selectChat.setAllCaps(false);
        selectChat.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        selectChat.setBackground(ui.pressable(ui.rounded(Color.TRANSPARENT, 10), 10, false));
        selectChat.setPadding(ui.dp(4), 0, ui.dp(6), 0);
        selectChat.setSingleLine(true);
        selectChat.setEllipsize(TextUtils.TruncateAt.END);
        heading.addView(selectChat, new LinearLayout.LayoutParams(-1, ui.dp(31)));
        selectChat.setOnClickListener(v -> chooseChat());

        LinearLayout statusLine = new LinearLayout(this);
        statusLine.setGravity(Gravity.CENTER_VERTICAL);
        statusLine.setPadding(ui.dp(4), 0, 0, 0);
        View dot = new View(this);
        connectionDot = new GradientDrawable();
        connectionDot.setShape(GradientDrawable.OVAL);
        connectionDot.setColor(ui.surface(255, 159, 10));
        dot.setBackground(connectionDot);
        LinearLayout.LayoutParams dotSpace = new LinearLayout.LayoutParams(ui.dp(6), ui.dp(6));
        dotSpace.rightMargin = ui.dp(6);
        statusLine.addView(dot, dotSpace);

        status = ui.text("正在连接电脑…", 11, ui.muted);
        status.setTextIsSelectable(false);
        status.setSingleLine(true);
        status.setEllipsize(TextUtils.TruncateAt.END);
        status.setContentDescription("切换连接方式");
        statusLine.addView(status);
        heading.addView(statusLine);
        status.setOnClickListener(v -> connection.connectionModeDialog(v));
        statusLine.setOnClickListener(v -> connection.connectionModeDialog(status));

        header.addView(heading, new LinearLayout.LayoutParams(0, ui.dp(56), 1));
        usageRings = new UsageRingsView(this);
        usageRings.setVisibility(View.GONE);
        header.addView(usageRings, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
        usageRings.setOnClickListener(v -> usageDialog());

        usageBadge = ui.text("今日 --", 12, ui.accent);
        usageBadge.setTextIsSelectable(false);
        usageBadge.setSingleLine(true);
        usageBadge.setGravity(Gravity.CENTER);
        usageBadge.setPadding(ui.dp(10), ui.dp(6), ui.dp(10), ui.dp(6));
        GradientDrawable badgeBg = ui.rounded(palette.dark ? Color.argb(38, 48, 209, 88) : Color.argb(24, 22, 128, 61), 16);
        badgeBg.setStroke(Math.max(1, ui.dp(1)), palette.dark ? Color.argb(90, 48, 209, 88) : Color.argb(70, 22, 128, 61));
        usageBadge.setBackground(ui.pressable(badgeBg, 16, false));
        usageBadge.setContentDescription("查看今日 Token 消耗明细");
        usageBadge.setOnClickListener(v -> usageDialog());
        LinearLayout.LayoutParams badgeParams = new LinearLayout.LayoutParams(-2, ui.dp(34));
        badgeParams.gravity = Gravity.CENTER_VERTICAL;
        header.addView(usageBadge, badgeParams);
        updateUsageIndicator();
        root.addView(header);

        renderRevision++;
        deferredRows = null;
        displayedChat = "";
        listScrolling = false;

        scroll = new TranscriptListView(this);
        scroll.setItemsCanFocus(true);
        scroll.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);
        scroll.onViewportSettled = this::updateLatestJump;
        scroll.onScrollSettled = () -> {
            listScrolling = false;
            if (deferredRows != null) {
                renderHandler.removeCallbacks(flushRows);
                List<ChatRows.Row> rows = deferredRows;
                deferredRows = null;
                applyRows(rows);
            }
        };
        scroll.setDivider(null);
        scroll.setDividerHeight(0);
        scroll.setCacheColorHint(Color.TRANSPARENT);
        scroll.setSelector(android.R.color.transparent);
        scroll.setClipToPadding(false);
        scroll.setPadding(0, ui.dp(20), 0, ui.dp(20));
        scroll.setVerticalScrollBarEnabled(false);
        chatAdapter = new ChatAdapter();
        scroll.setAdapter(chatAdapter);

        LinearLayout historyArea = new LinearLayout(this);
        FrameLayout transcript = new FrameLayout(this);
        transcript.addView(scroll, new FrameLayout.LayoutParams(-1, -1));

        latestJump = ui.text("↓ 回到最新", 12, ui.foreground);
        latestJump.setTextIsSelectable(false);
        latestJump.setGravity(Gravity.CENTER);
        latestJump.setPadding(ui.dp(14), 0, ui.dp(14), 0);
        latestJump.setBackground(ui.pressable(ui.cardSurface(49, 49, 49, 22), 22, false));
        latestJump.setElevation(ui.dp(4));
        latestJump.setOnClickListener(v -> {
            if (chatAdapter.getCount() > 0) scroll.showLatest();
        });
        FrameLayout.LayoutParams jumpParams = new FrameLayout.LayoutParams(-2, ui.dp(40), Gravity.BOTTOM | Gravity.RIGHT);
        jumpParams.setMargins(0, 0, ui.dp(12), ui.dp(10));
        transcript.addView(latestJump, jumpParams);
        latestJump.setVisibility(View.GONE);
        historyArea.addView(transcript, new LinearLayout.LayoutParams(0, -1, 1));

        jumpRail = new ConversationRail(this, new ConversationRail.Listener() {
            @Override public void preview(ConversationRail.Entry entry, int index, int count, float y) {
                showRailPreview(entry, index, count, y);
            }
            @Override public void commit(ConversationRail.Entry entry) { jumpTo(entry.key); }
            @Override public void end() { dismissRailPreview(); }
        });
        jumpRail.setOnClickListener(v -> jumpDialog());
        historyArea.addView(jumpRail, new LinearLayout.LayoutParams(ui.dp(30), -1));
        railChat = "";
        root.addView(historyArea, new LinearLayout.LayoutParams(-1, 0, 1));

        scroll.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override public void onScroll(AbsListView v, int first, int count, int total) {
                scroll.viewportMoved();
                highlightJumpRail(first);
                updateLatestJump();
            }
            @Override public void onScrollStateChanged(AbsListView v, int state) {
                scroll.scrollStateChanged(state);
                listScrolling = state != SCROLL_STATE_IDLE;
                if (!listScrolling && deferredRows != null) {
                    renderHandler.removeCallbacks(flushRows);
                    List<ChatRows.Row> rows = deferredRows;
                    deferredRows = null;
                    applyRows(rows);
                }
            }
        });

        questionArea = new InlineQuestionsView(this, () -> root.getHeight() - root.getPaddingTop() - root.getPaddingBottom());
        questionContent = ui.vertical();
        questionArea.addView(questionContent);
        questionArea.setVisibility(View.GONE);
        questionSignature = "";
        questionChat = "";
        root.addView(questionArea, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout dock = ui.vertical();
        dock.setPadding(ui.dp(10), ui.dp(4), ui.dp(10), ui.dp(8));
        dock.setBackground(ui.cardSurface(38, 38, 38, 24));

        queueChip = ui.text("", 12, ui.accent);
        queueChip.setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(6));
        queueChip.setBackground(ui.pressable(ui.rounded(Color.TRANSPARENT, 12), 12, false));
        queueChip.setTextIsSelectable(false);
        queueChip.setVisibility(View.GONE);
        queueChip.setOnClickListener(v -> queueDialog());
        dock.addView(queueChip);

        composer = ui.field("发送消息");
        composer.setBackgroundColor(Color.TRANSPARENT);
        composer.setSingleLine(false);
        composer.setMaxLines(6);
        composer.setMinLines(1);
        composer.setPadding(ui.dp(12), ui.dp(12), ui.dp(8), ui.dp(12));
        composer.setText(drafts.containsKey(selectedThreadId) ? drafts.get(selectedThreadId) : "");

        HorizontalScrollView attachmentScroll = new HorizontalScrollView(this);
        attachmentScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout attachmentStrip = new LinearLayout(this);
        attachmentStrip.setPadding(ui.dp(4), ui.dp(6), ui.dp(4), ui.dp(4));
        attachmentScroll.addView(attachmentStrip);
        dock.addView(attachmentScroll);
        attachmentScroll.setVisibility(View.GONE);

        LinearLayout inputRow = new LinearLayout(this);
        inputRow.setGravity(Gravity.BOTTOM);
        addAttachment = ui.icon("plus", "添加图片或文件", false);
        inputRow.addView(addAttachment, new LinearLayout.LayoutParams(ui.dp(44), ui.dp(48)));
        addAttachment.setOnClickListener(v -> attachments.choose());
        inputRow.addView(composer, new LinearLayout.LayoutParams(0, -2, 1));
        dock.addView(inputRow);

        LinearLayout controls = new LinearLayout(this);
        controls.setGravity(Gravity.CENTER_VERTICAL);
        modelChoice = ui.powerText("选择模型  ⌄", 12, ui.muted);
        modelChoice.setTextIsSelectable(false);
        modelChoice.setSingleLine(true);
        modelChoice.setEllipsize(TextUtils.TruncateAt.END);
        modelChoice.setPadding(ui.dp(10), ui.dp(10), ui.dp(4), ui.dp(10));
        modelChoice.setBackground(ui.pressable(ui.rounded(Color.TRANSPARENT, 12), 12, false));
        modelChoice.setContentDescription("选择模型与思考强度");
        modelChoice.setOnClickListener(v -> modelPicker.openDialog());
        controls.addView(modelChoice, new LinearLayout.LayoutParams(0, ui.dp(48), 1));

        sendModeChoice = ui.text("排队  ⌄", 12, ui.foreground);
        sendModeChoice.setTextIsSelectable(false);
        sendModeChoice.setGravity(Gravity.CENTER);
        sendModeChoice.setBackground(ui.pressable(ui.rounded(Color.TRANSPARENT, 12), 12, false));
        sendModeChoice.setPadding(ui.dp(8), 0, ui.dp(8), 0);
        sendModeChoice.setOnClickListener(v -> chooseSendMode());
        controls.addView(sendModeChoice, new LinearLayout.LayoutParams(ui.dp(76), ui.dp(48)));

        send = ui.icon("send", "发送消息", true);
        controls.addView(send, new LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)));
        dock.addView(controls);

        usageStrip = ui.text("", 11, ui.muted);
        usageStrip.setTextIsSelectable(false);
        usageStrip.setSingleLine(true);
        usageStrip.setEllipsize(TextUtils.TruncateAt.END);
        usageStrip.setGravity(Gravity.CENTER);
        usageStrip.setPadding(ui.dp(8), ui.dp(2), ui.dp(8), ui.dp(2));
        usageStrip.setVisibility(View.GONE);
        usageStrip.setOnClickListener(v -> {
            String full = UsagePresentation.turnSummaryText(UsagePresentation.latestTurnUsage(currentThread));
            if (!full.isEmpty()) ui.toast(full);
        });
        dock.addView(usageStrip);
        root.addView(dock);

        send.setOnLongClickListener(v -> {
            if (speechInput != null && speechInput.running()) speechInput.stop();
            else if (composer.getText().toString().trim().isEmpty()) beginVoiceInput();
            else ui.toast("点击发送消息");
            return true;
        });

        sendStatus = ui.text("正在同步聊天状态…", 11, ui.muted);
        sendStatus.setGravity(Gravity.CENTER);
        sendStatus.setTextIsSelectable(false);
        root.addView(sendStatus);
        sendStatus.setOnClickListener(view -> {
            ui.toast("正在重新同步所选聊天");
            beginPolling(true);
        });

        send.setOnClickListener(view -> {
            if (speechInput != null && speechInput.running()) {
                if (composer.getText().toString().trim().isEmpty()) {
                    speechInput.stop();
                    return;
                }
                cancelVoice();
            }
            String action = composerAction();
            if ("interrupt".equals(action)) {
                try {
                    command(new JSONObject().put("op", "interrupt").put("turnId", MobileState.activeTurnId(currentThread)), false);
                } catch (Exception e) {
                    ui.toast(ui.error(e));
                }
            } else if (!"none".equals(action)) {
                submit(action);
            } else if (composer.getText().toString().trim().isEmpty() && !isSending()) {
                ui.toast("长按按钮，语音输入");
            }
        });

        composer.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int c, int f) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (!voiceUpdating && speechInput != null && speechInput.running()) cancelVoice();
                setButtons(currentThread != null && currentThread.optBoolean("ready"));
            }
            @Override public void afterTextChanged(Editable e) {}
        });

        attachments.bind(attachmentStrip);
        setButtons(false);

        RemoteApi client = api;
        worker.execute(() -> {
            try {
                JSONObject cached = MobileState.offline(new HistoryCache(this, client.fingerprint).load());
                runOnUiThread(() -> {
                    if (api != client || isDestroyed() || (currentState != null && currentState.optBoolean("online"))) return;
                    try { render(cached); } catch (Exception ignored) {}
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    if (api == client) status.setText("本地缓存读取失败，将重新同步电脑历史");
                });
            }
        });
    }

    private void restoreSavedNetwork() {
        if ("natpierce".equals(NetworkSettings.preferences(this).getString("networkMode", "lan"))) {
            if (api == null || NatPierceVpnService.running || networkRestoreAttempted) return;
            networkRestoreAttempted = true;
            if (!getSharedPreferences("natpierce-runtime", MODE_PRIVATE).getBoolean("autoConnect", false)) return;
            try {
                JSONObject saved = new SecureSession(this, "natpierce").load();
                if (saved != null && !saved.optString("target").isEmpty() && VpnService.prepare(this) == null) {
                    startForegroundService(new Intent(this, NatPierceVpnService.class).setAction("connect"));
                } else {
                    ui.toast("请在设置 → 皎月连中连接电脑并授权 VPN");
                }
            } catch (Exception ignored) {
                ui.toast("请在设置 → 皎月连中重新连接");
            }
            return;
        }
        if (api == null || EasyTierVpnService.running || restoreVpnPermission || networkRestoreAttempted
            || !"easytier".equals(NetworkSettings.preferences(this).getString("networkMode", "lan"))) {
            return;
        }
        try {
            if (new SecureSession(this, "easytier").load() == null) return;
            networkRestoreAttempted = true;
            Intent permission = VpnService.prepare(this);
            if (permission == null) {
                startForegroundService(new Intent(this, EasyTierVpnService.class));
            } else {
                restoreVpnPermission = true;
                startActivityForResult(permission, 206);
            }
        } catch (Exception ignored) {
            ui.toast("自动组网未启动，请在设置中检查 EasyTier");
        }
    }

    private void scheduleRows() {
        if (!isDestroyed() && currentThread != null && !renderHandler.hasCallbacks(prepareRows)) {
            renderHandler.post(prepareRows);
        }
    }

    private int firstRowTop() {
        View first = scroll.getChildAt(0);
        return first == null ? 0 : first.getTop();
    }

    private void deferRows(List<ChatRows.Row> rows) {
        deferredRows = rows;
        if (!renderHandler.hasCallbacks(flushRows)) {
            deferredFirst = scroll.getFirstVisiblePosition();
            deferredTop = firstRowTop();
            renderHandler.postDelayed(flushRows, 250);
        }
    }

    private void flushRowsWhenStill() {
        if (isDestroyed() || deferredRows == null) return;
        int first = scroll.getFirstVisiblePosition();
        int top = firstRowTop();
        // Native lists can miss IDLE when a fling is interrupted by selection
        // or layout. Observe actual movement instead of waiting indefinitely.
        if (listScrolling && (first != deferredFirst || top != deferredTop)) {
            deferredFirst = first;
            deferredTop = top;
            renderHandler.postDelayed(flushRows, 250);
            return;
        }
        listScrolling = false;
        scroll.clearUserScrolling();
        List<ChatRows.Row> rows = deferredRows;
        deferredRows = null;
        applyRows(rows);
    }

    private String sendMode() {
        return getPreferences(MODE_PRIVATE).getString("sendMode:" + (api == null ? "" : api.fingerprint), "queue");
    }

    private String composerAction() {
        String draft = composer.getText().toString();
        if (draft.trim().isEmpty() && attachments != null && attachments.hasFiles()) draft = "附件";
        return MobileState.composerAction(currentState, currentThread, isSending(), draft, sendMode());
    }

    private void chooseSendMode() {
        LinearLayout choices = ui.vertical();
        choices.setPadding(ui.dp(8), ui.dp(8), ui.dp(8), ui.dp(8));
        choices.setBackground(ui.cardSurface(43, 43, 43, 18));
        final PopupWindow[] menu = {null};
        String[] modes = {"queue", "steer"};
        String[] titles = {"排队发送", "立即插话"};
        String[] details = {"当前任务完成后，按顺序执行", "将消息立即补充到正在执行的任务"};
        for (int i = 0; i < modes.length; i++) {
            String mode = modes[i];
            boolean selected = mode.equals(sendMode());
            LinearLayout row = ui.vertical();
            row.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10));
            row.setBackground(ui.rounded(selected ? ui.surface(58, 58, 58) : Color.TRANSPARENT, 12));
            TextView title = ui.text(titles[i] + (selected ? "  ✓" : ""), 15, ui.foreground);
            title.setTextIsSelectable(false);
            row.addView(title);
            TextView detail = ui.text(details[i], 12, ui.muted);
            detail.setTextIsSelectable(false);
            row.addView(detail);
            choices.addView(row);
            row.setOnClickListener(v -> {
                getPreferences(MODE_PRIVATE).edit().putString("sendMode:" + (api == null ? "" : api.fingerprint), mode).apply();
                menu[0].dismiss();
                setButtons(currentThread != null && currentThread.optBoolean("ready"));
            });
        }
        menu[0] = AnchoredMenu.show(this, sendModeChoice, choices, ui.dp(290), false);
    }

    private void submit(String operation) {
        String blocked = MobileState.unavailableReason(currentState, currentThread, isSending());
        if (!blocked.isEmpty()) {
            ui.toast(blocked);
            return;
        }
        String value = composer.getText().toString();
        if (value.trim().isEmpty() && !attachments.hasFiles()) {
            ui.toast("请先输入消息或选择附件");
            return;
        }
        if (!attachments.ready()) {
            ui.toast("请等待附件上传完成，上传失败的附件可点击重试");
            return;
        }
        JSONArray uploaded = attachments.ids();
        String computer = api.fingerprint;
        String chat = selectedThreadId;
        if (value.trim().isEmpty()) value = "请查看附件。";
        try {
            JSONObject payload = new JSONObject().put("op", operation).put("text", value);
            if (uploaded.length() > 0) payload.put("attachments", uploaded);
            command(payload, true, () -> attachments.sent(computer, chat, uploaded));
        } catch (Exception e) {
            ui.toast(ui.error(e));
        }
    }

    private void command(JSONObject payload, boolean clearComposer) {
        command(payload, clearComposer, null, null);
    }

    private void command(JSONObject payload, boolean clearComposer, Runnable confirmed) {
        command(payload, clearComposer, confirmed, null);
    }

    private void command(JSONObject payload, boolean clearComposer, Runnable confirmed, Runnable failed) {
        if (currentThread == null || api == null || isSending()) return;
        try {
            if (!payload.has("threadId")) payload.put("threadId", currentThread.getString("id"));
        } catch (Exception e) {
            return;
        }
        RemoteApi client = api;
        int epoch = generation;
        String textBefore = composer.getText().toString();
        String id = UUID.randomUUID().toString();
        String chat = payload.optString("threadId");
        final Set<String> before;
        try {
            before = new HashSet<>(SentMessages.users(currentThread).keySet());
        } catch (Exception e) {
            return;
        }
        if (!commands.begin(chat, id)) return;
        setButtons(false);
        RemoteApi channel = client.readChannel();
        commandChannels.put(id, channel);
        worker.execute(() -> {
            try {
                channel.call("POST", "/v1/command", payload, id);
                runOnUiThread(() -> {
                    if (epoch == generation && client == api) {
                        if (clearComposer && ("start".equals(payload.optString("op")) || "steer".equals(payload.optString("op")))) {
                            sentMessages.accepted(chat, id, payload.optString("text"), before);
                            if (chat.equals(selectedThreadId)) {
                                renderRevision++;
                                scheduleRows();
                            }
                        }
                        if (clearComposer && payload.optString("threadId").equals(selectedThreadId) && composer.getText().toString().equals(textBefore)) {
                            composer.setText("");
                            drafts.remove(selectedThreadId);
                        }
                        if ("model".equals(payload.optString("op"))) {
                            modelPicker.onModelUpdated(client, payload.optString("threadId"), payload);
                        }
                        if (confirmed != null) confirmed.run();
                    }
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    if (epoch == generation && client == api) {
                        if (failed != null) failed.run();
                        ui.toast("提交未确认，请检查聊天状态后再操作：" + ui.error(e));
                    }
                });
            } finally {
                channel.cancel();
                runOnUiThread(() -> {
                    commandChannels.remove(id);
                    commands.finish(chat, id);
                    if (epoch == generation && client == api) {
                        setButtons(currentThread != null && currentThread.optBoolean("ready"));
                    }
                });
            }
        });
    }

    private void setButtons(boolean ready) {
        if (send == null) return;
        if (attachments != null) attachments.sync();
        boolean active = !MobileState.activeTurnId(currentThread).isEmpty();
        String reason = MobileState.unavailableReason(currentState, currentThread, isSending());
        ready = ready && reason.isEmpty();
        String action = composerAction();

        if (sendModeChoice != null) {
            sendModeChoice.setText("steer".equals(sendMode()) ? "插话  ⌄" : "排队  ⌄");
            sendModeChoice.setContentDescription("发送模式：" + ("steer".equals(sendMode()) ? "立即插话" : "排队发送") + "，点击切换");
        }

        boolean dictating = speechInput != null && speechInput.running();
        boolean hasFiles = attachments != null && attachments.hasFiles();
        boolean empty = composer.getText().toString().trim().isEmpty() && !hasFiles;
        boolean stop = "interrupt".equals(action) && !dictating;
        boolean voice = empty && !stop && !isSending();

        send.setEnabled((ready && !"none".equals(action) || empty && !isSending()) && (!hasFiles || attachments.ready()));
        send.setAlpha(send.isEnabled() ? 1f : .35f);
        if (addAttachment != null) {
            addAttachment.setEnabled(api != null && !selectedThreadId.isEmpty() && !isSending());
            addAttachment.setAlpha(addAttachment.isEnabled() ? 1f : .4f);
        }

        String iconName = stop ? "stop" : voice ? "voice" : "send";
        String visualKey = iconName + ":" + stop + ":" + palette.dark;
        if (!visualKey.equals(lastSendVisualKey)) {
            lastSendVisualKey = visualKey;
            send.setBackground(ui.pressable(ui.rounded(stop ? ui.foreground : (palette.dark ? 0xff3478f6 : 0xff2867d7), 22), 22, stop));
            UiIcon image = new UiIcon(iconName, stop ? ui.background : Color.WHITE);
            image.setBounds(0, 0, ui.dp(20), ui.dp(20));
            send.setCompoundDrawables(image, null, null, null);
        }

        send.setContentDescription(
            dictating && empty ? "正在语音输入，点击结束"
                : isSending() ? "正在提交"
                : stop ? "停止当前回复，长按语音输入"
                : voice ? "语音输入，长按开始"
                : "queue".equals(action) ? "排队发送"
                : "steer".equals(action) ? "插话发送"
                : "发送消息"
        );

        JSONArray queued = currentThread == null ? null : currentThread.optJSONArray("queuedMessages");
        if (queueChip != null) {
            int count = queued == null ? 0 : queued.length();
            queueChip.setVisibility(count == 0 ? View.GONE : View.VISIBLE);
            queueChip.setText(
                (!active && currentThread != null && currentThread.optBoolean("queueResumeSupported") ? "队列待继续 " : "已排队 ")
                    + count + " 条 · " + (!active ? "点击继续或查看" : "点击查看")
            );
        }

        if (sendStatus != null) {
            sendStatus.setText(
                dictating && !voiceStatus.isEmpty() ? voiceStatus
                    : reason.isEmpty()
                    ? (active
                        ? (stop ? "正在回复 · 点击方形按钮停止"
                            : "queue".equals(action) ? "排队模式 · 当前任务结束后按顺序发送" : "插话模式 · 立即补充到当前任务")
                        : "queue".equals(action) ? "消息将加入现有队列，按顺序发送" : "消息发送至电脑上的 Codex")
                    : reason + " · 点此重新同步"
            );
        }
    }

    private void queueDialog() {
        if (currentThread == null) return;
        JSONArray messages = currentThread.optJSONArray("queuedMessages");
        if (messages == null || messages.length() == 0) {
            ui.toast("暂无排队消息");
            return;
        }
        Dialog dialog = ui.fullscreenDialog();
        LinearLayout page = ui.panel(dialog, "排队消息");
        ScrollView listScroll = new ScrollView(this);
        LinearLayout items = ui.vertical();
        listScroll.addView(items);
        page.addView(listScroll, new LinearLayout.LayoutParams(-1, 0, 1));

        if (MobileState.activeTurnId(currentThread).isEmpty()) {
            Button resume = ui.button("继续执行队列（从第一条开始）");
            items.addView(resume);
            resume.setEnabled(currentThread.optBoolean("queueResumeSupported") && !isSending());
            if (!currentThread.optBoolean("queueResumeSupported")) {
                items.addView(ui.text("请更新电脑插件与实时聊天兼容桥后继续队列。", 12, ui.muted));
            }
            String firstId = messages.optJSONObject(0) == null ? "" : messages.optJSONObject(0).optString("id");
            resume.setOnClickListener(v -> {
                try {
                    resume.setEnabled(false);
                    command(new JSONObject().put("op", "queue-resume").put("messageId", firstId), false, dialog::dismiss, () -> resume.setEnabled(true));
                } catch (Exception e) {
                    resume.setEnabled(true);
                    ui.toast(ui.error(e));
                }
            });
        }

        for (int i = 0; i < messages.length(); i++) {
            JSONObject message = messages.optJSONObject(i);
            if (message == null) continue;
            String messageId = message.optString("id");
            String messageText = message.optString("text");
            String state = message.optString("status");
            boolean editable = !"sending".equals(state) && !"outcome-unknown".equals(state) && !isSending();
            boolean sendable = editable && currentThread.optBoolean("ready");

            LinearLayout card = ui.vertical();
            card.setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12));
            card.setBackground(ui.cardSurface(38, 38, 38, 18));
            TextView label = ui.text((i + 1) + ". " + messageText, 14, ui.foreground);
            label.setMaxLines(6);
            card.addView(label);

            LinearLayout rowTop = new LinearLayout(this);
            rowTop.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams topSpace = new LinearLayout.LayoutParams(-1, -2);
            topSpace.topMargin = ui.dp(8);
            card.addView(rowTop, topSpace);

            addQueueActionButton(rowTop, "立即发送", true, sendable, false, v -> {
                try {
                    command(new JSONObject().put("op", "queue-send-now").put("messageId", messageId), false, dialog::dismiss);
                } catch (Exception e) {
                    ui.toast(ui.error(e));
                }
            });
            addQueueActionButton(rowTop, "编辑", false, editable, true, v -> editQueuedDialog(messageId, messageText, dialog));

            LinearLayout rowBottom = new LinearLayout(this);
            rowBottom.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams bottomSpace = new LinearLayout.LayoutParams(-1, -2);
            bottomSpace.topMargin = ui.dp(8);
            card.addView(rowBottom, bottomSpace);

            addQueueActionButton(rowBottom, "撤回编辑", false, editable, false, v -> {
                try {
                    command(new JSONObject().put("op", "queue-remove").put("messageId", messageId), false, () -> {
                        restoreTextToComposer(messageText);
                        dialog.dismiss();
                        ui.toast("已撤回到输入框");
                    });
                } catch (Exception e) {
                    ui.toast(ui.error(e));
                }
            });
            addQueueActionButton(rowBottom, "移出队列", false, editable, true, v -> {
                try {
                    command(new JSONObject().put("op", "queue-remove").put("messageId", messageId), false, dialog::dismiss);
                } catch (Exception e) {
                    ui.toast(ui.error(e));
                }
            });

            LinearLayout.LayoutParams space = new LinearLayout.LayoutParams(-1, -2);
            space.bottomMargin = ui.dp(10);
            items.addView(card, space);
        }

        dialog.show();
    }

    private void addQueueActionButton(LinearLayout row, String label, boolean primary, boolean enabled, boolean gapStart, View.OnClickListener listener) {
        Button button = primary ? ui.button(label) : ui.secondaryButton(label);
        button.setEnabled(enabled);
        button.setAlpha(enabled ? 1f : .4f);
        button.setOnClickListener(listener);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, ui.dp(42), 1);
        if (gapStart) params.leftMargin = ui.dp(8);
        row.addView(button, params);
    }

    private void editQueuedDialog(String messageId, String initialText, Dialog parentDialog) {
        LinearLayout container = ui.vertical();
        container.setPadding(ui.dp(20), ui.dp(8), ui.dp(20), 0);
        EditText input = ui.field("输入修改后的内容");
        input.setSingleLine(false);
        input.setMaxLines(6);
        input.setText(initialText);
        input.setSelection(input.getText().length());
        container.addView(input);

        new AlertDialog.Builder(this)
            .setTitle("编辑排队消息")
            .setView(container)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存", (d, w) -> {
                String updated = input.getText().toString().trim();
                if (updated.isEmpty() || updated.length() > 16000) {
                    ui.toast("请输入 1 到 16000 个字符的内容");
                    return;
                }
                try {
                    command(new JSONObject().put("op", "queue-edit").put("messageId", messageId).put("text", updated), false, () -> {
                        parentDialog.dismiss();
                        ui.toast("已更新排队消息");
                    });
                } catch (Exception e) {
                    ui.toast(ui.error(e));
                }
            })
            .show();
    }

    private void restoreTextToComposer(String text) {
        if (composer == null || text == null || text.isEmpty()) return;
        String current = composer.getText().toString();
        String merged = current.trim().isEmpty() ? text : text + "\n" + current;
        composer.setText(merged);
        composer.setSelection(Math.min(text.length(), merged.length()));
        composer.requestFocus();
    }

    private void render(JSONObject state) throws Exception {
        if (connectionGuideVisible) {
            currentState = state;
            return;
        }
        currentState = state;
        if (!selectedThreadId.isEmpty() && selectedThreadId.equals(state.optString("recoveredSelectionFrom"))) {
            drafts.put(selectedThreadId, composer == null ? "" : composer.getText().toString());
            selectedThreadId = state.optString("selectedThreadId");
            if (composer != null) composer.setText(drafts.containsKey(selectedThreadId) ? drafts.get(selectedThreadId) : "");
        }
        if (appUpdates != null && api != null && state.optBoolean("online")) {
            appUpdates.desktop(state.optString("desktopVersion"), api.fingerprint);
        }

        JSONArray threads = state.optJSONArray("threads");
        if (threads == null) threads = new JSONArray();
        if (selectedThreadId.isEmpty()) selectedThreadId = state.optString("selectedThreadId");
        if (selectedThreadId.isEmpty() && threads.length() > 0 && state.optString("recoveredSelectionFrom").isEmpty()) {
            selectedThreadId = threads.getJSONObject(0).getString("id");
        }

        currentThread = null;
        for (int i = 0; i < threads.length(); i++) {
            if (threads.getJSONObject(i).getString("id").equals(selectedThreadId)) {
                currentThread = threads.getJSONObject(i);
            }
        }
        if (currentThread != null) {
            JSONObject visibleThread = MobileState.copyFields(currentThread);
            JSONArray questions = visibleThread.optJSONArray("questions");
            JSONArray shown = new JSONArray();
            Set<String> hidden = getSharedPreferences("dismissedQuestions", MODE_PRIVATE)
                .getStringSet("keys", Collections.emptySet());
            if (questions != null) {
                for (int i = 0; i < questions.length(); i++) {
                    JSONObject request = questions.getJSONObject(i);
                    if (!hidden.contains(approvalAndQuestionUi.dismissalKey(request))) shown.put(request);
                }
            }
            visibleThread.put("questions", shown);
            currentThread = visibleThread;
        }

        updateConnectionDot();
        updateUsageIndicator();
        updateQuestionCards();

        if (currentThread == null) {
            status.setText(state.optBoolean("online") ? "正在加载所选聊天历史…" : "离线 · " + SessionService.message);
            setButtons(false);
            updateUsageStrip();
            if (!selectedThreadId.isEmpty() && selectedThreadId.equals(displayedChat) && chatAdapter.getCount() > 0) {
                return;
            }
            renderRevision++;
            renderHandler.removeCallbacks(prepareRows);
            deferredRows = null;
            chatAdapter.clearRichCache();
            chatAdapter.replace(Collections.emptyList());
            jumpRail.entries(Collections.emptyList());
            jumpRail.cancel();
            railChat = "";
            displayedChat = "";
            return;
        }

        selectChat.setText(currentThread.optString("name", "Codex"));
        String stopSummary = MobileState.turnStopSummary(currentThread);
        status.setText(
            !state.optBoolean("online") ? "离线 · 显示本地保存记录 · " + SessionService.message
                : currentThread.optBoolean("ready")
                ? (currentThread.optJSONArray("approvals") != null && currentThread.optJSONArray("approvals").length() > 0 ? "等待审批"
                    : currentThread.optJSONArray("questions") != null && currentThread.optJSONArray("questions").length() > 0 ? "等待回复"
                    : !MobileState.activeTurnId(currentThread).isEmpty() ? "正在处理"
                    : !stopSummary.isEmpty() ? stopSummary : "已连接电脑")
                : ("systemError".equals(currentThread.optString("runtimeStatus"))
                    ? "电脑端运行异常 · 点击重新同步"
                    : "已连接 · 历史可读，桌面聊天尚未就绪")
        );
        if (!SessionService.cacheFailure.isEmpty()) status.append(" · " + SessionService.message);
        status.append(" · " + connection.networkModeLabel());

        String selectedModel = currentThread.optString("model");
        String effort = currentThread.optString("reasoningEffort");
        ((PowerLabel) modelChoice).power("ultra".equals(effort), "priority".equals(currentThread.optString("serviceTier")));
        modelChoice.setText(
            selectedModel.isEmpty()
                ? "选择模型  ⌄"
                : ModelPresentation.name(selectedModel) + (effort.isEmpty() ? "" : " · " + ModelPresentation.effort(effort)) + "  ⌄"
        );
        setButtons(currentThread.optBoolean("ready"));
        updateUsageStrip();
        modelPicker.loadModels(false);

        renderRevision++;
        if (!currentThread.optString("id").equals(displayedChat)) {
            deferredRows = null;
            renderHandler.removeCallbacks(prepareRows);
            renderHandler.post(prepareRows);
        } else if (!renderHandler.hasCallbacks(prepareRows)) {
            renderHandler.postDelayed(prepareRows, 100);
        }
    }

    private void updateConnectionDot() {
        if (connectionDot == null) return;
        String state = UsagePresentation.connection(currentState, currentThread, SessionService.phase);
        int color;
        switch (state) {
            case "connected": color = ui.surface(48, 209, 88); break;
            case "busy": color = ui.surface(10, 132, 255); break;
            case "error": color = ui.surface(255, 69, 58); break;
            case "offline": color = ui.surface(142, 142, 147); break;
            default: color = ui.surface(255, 159, 10); break;
        }
        connectionDot.setColor(color);
    }

    private void updateQuestionCards() {
        if (questionArea == null) return;
        JSONArray questions = currentThread == null ? null : currentThread.optJSONArray("questions");
        boolean active = currentThread != null && currentThread.optBoolean("ready") && !MobileState.activeTurnId(currentThread).isEmpty();
        if (!active || questions == null) questions = new JSONArray();
        String signature = questions.toString();
        String chat = currentThread == null ? "" : currentThread.optString("id");
        if (signature.equals(questionSignature) && chat.equals(questionChat)) return;
        questionSignature = signature;
        questionChat = chat;
        questionContent.removeAllViews();
        for (int i = 0; i < questions.length(); i++) {
            JSONObject request = questions.optJSONObject(i);
            if (request != null) {
                View card = approvalAndQuestionUi.questionCard(new ChatRows.Row(chat + ":question:" + request.optString("id"), "question", request), chat);
                LinearLayout.LayoutParams space = new LinearLayout.LayoutParams(-1, -2);
                space.bottomMargin = ui.dp(8);
                questionContent.addView(card, space);
            }
        }
        questionArea.setVisibility(questionContent.getChildCount() == 0 ? View.GONE : View.VISIBLE);
    }

    private JSONObject visibleUsage() {
        return api != null && api.fingerprint.equals(SessionService.usageComputer) ? SessionService.usage : null;
    }

    private void updateUsageStrip() {
        if (usageStrip == null) return;
        String text = UsagePresentation.composerStatusText(UsagePresentation.latestTurnUsage(currentThread));
        if (text.isEmpty()) {
            usageStrip.setVisibility(View.GONE);
        } else {
            usageStrip.setText(text);
            usageStrip.setVisibility(View.VISIBLE);
        }
    }

    private void updateUsageIndicator() {
        JSONObject value = visibleUsage();
        boolean online = currentState != null && currentState.optBoolean("online");
        JSONObject tokenStats = value == null ? null : value.optJSONObject("tokenStats");
        boolean hasQuota = value != null && (value.optJSONObject("primary") != null || value.optJSONObject("secondary") != null);
        if (usageRings != null && usageBadge != null) {
            if (tokenStats == null && hasQuota) {
                usageRings.setVisibility(View.VISIBLE);
                usageBadge.setVisibility(View.GONE);
                usageRings.quota(value, online);
            } else {
                usageRings.setVisibility(View.GONE);
                usageBadge.setVisibility(View.VISIBLE);
                usageBadge.setText(UsagePresentation.todayBadgeText(value));
                usageBadge.setAlpha(!online || value == null || value.optBoolean("stale") ? 0.65f : 1f);
            }
        }
        if (usageSummary != null && usagePopup != null && usagePopup.isShowing()) fillUsageDetails(value, online);
    }

    private String usageLine(JSONObject window, String fallback) {
        String label = UsagePresentation.period(window, fallback) + " · " + UsagePresentation.percent(window);
        long reset = window == null ? 0 : window.optLong("resetsAt");
        if (reset > 0) {
            label += "\n" + (reset * 1000L <= System.currentTimeMillis()
                ? "等待额度刷新"
                : "重置于 " + usageResetFormat.format(new Date(reset * 1000L)));
        }
        return label;
    }

    private void fillUsageDetails(JSONObject value, boolean online) {
        JSONObject stats = value == null ? null : value.optJSONObject("tokenStats");
        if (stats != null) {
            String date = stats.optString("date", "今天");
            long total = stats.optLong("totalTokens");
            long input = stats.optLong("inputTokens");
            long cached = stats.optLong("cachedInputTokens");
            long output = stats.optLong("outputTokens");
            long calls = stats.optLong("calls");
            usageSummary.setText(
                date + " · 共 " + UsagePresentation.fullCount(total) + " tokens（" + calls + " 次）\n"
                    + "输入 " + UsagePresentation.fullCount(input)
                    + " · 缓存 " + UsagePresentation.fullCount(cached)
                    + " (" + UsagePresentation.percentText(stats.optDouble("cacheHitPercent")) + ")"
                    + " · 输出 " + UsagePresentation.fullCount(output)
            );
            usageBreakdown.removeAllViews();
            JSONArray providers = stats.optJSONArray("providers");
            if (providers == null || providers.length() == 0) {
                usageBreakdown.addView(ui.text("今天还没有记录到模型调用。", 13, ui.muted));
            } else {
                for (int i = 0; i < providers.length(); i++) {
                    JSONObject p = providers.optJSONObject(i);
                    if (p == null) continue;
                    LinearLayout box = ui.vertical();
                    box.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10));
                    box.setBackground(ui.cardSurface(48, 48, 52, 14));
                    boolean autoRouted = p.optBoolean("autoRouted");
                    String titleText = p.optString("provider", "未知")
                        + (autoRouted ? "（按模型）" : "")
                        + "  ·  " + UsagePresentation.fullCount(p.optLong("totalTokens"));
                    TextView pTitle = ui.text(titleText, 13, ui.foreground);
                    pTitle.setTypeface(null, Typeface.BOLD);
                    box.addView(pTitle);
                    TextView pSub = ui.text(
                        "输入 " + UsagePresentation.compactCount(p.optLong("inputTokens"))
                            + " · 缓存 " + UsagePresentation.percentText(p.optDouble("cacheHitPercent"))
                            + " · 输出 " + UsagePresentation.compactCount(p.optLong("outputTokens"))
                            + " · " + p.optLong("calls") + " 次",
                        11,
                        ui.muted
                    );
                    box.addView(pSub);

                    JSONArray models = p.optJSONArray("models");
                    if (models != null && !autoRouted) {
                        for (int j = 0; j < models.length(); j++) {
                            JSONObject m = models.optJSONObject(j);
                            if (m == null) continue;
                            TextView mLine = ui.text(
                                "  · " + m.optString("model") + "  " + UsagePresentation.fullCount(m.optLong("totalTokens"))
                                    + "（入 " + UsagePresentation.compactCount(m.optLong("inputTokens"))
                                    + " / 缓 " + UsagePresentation.compactCount(m.optLong("cachedInputTokens"))
                                    + " / 出 " + UsagePresentation.compactCount(m.optLong("outputTokens"))
                                    + " · " + m.optLong("calls") + " 次）",
                                11,
                                ui.foreground
                            );
                            mLine.setPadding(0, ui.dp(4), 0, 0);
                            box.addView(mLine);
                        }
                    }
                    LinearLayout.LayoutParams space = new LinearLayout.LayoutParams(-1, -2);
                    if (i > 0) space.topMargin = ui.dp(8);
                    usageBreakdown.addView(box, space);
                }
            }
        } else {
            usageSummary.setText("暂未取得今日 Token 统计，请保持电脑连接。");
            usageBreakdown.removeAllViews();
            if (value != null && (value.optJSONObject("primary") != null || value.optJSONObject("secondary") != null)) {
                usageBreakdown.addView(ui.text("外环 · " + usageLine(value.optJSONObject("primary"), "短周期"), 13, UsageRingsView.OUTER));
                usageBreakdown.addView(ui.text("内环 · " + usageLine(value.optJSONObject("secondary"), "长周期"), 13, UsageRingsView.INNER));
            }
        }
        long at = value == null ? 0 : value.optLong("updatedAt");
        usageUpdated.setText(
            value == null || !value.optBoolean("available") ? "暂未取得统计数据，请保持电脑连接。"
                : (!online ? "离线 · " : value.optBoolean("stale") ? "上次读取 · " : "更新于 ")
                + (at > 0 ? usageTimeFormat.format(new Date(at)) : "未知时间")
        );
    }

    private void usageDialog() {
        if (usagePopup != null) usagePopup.dismiss();
        if (api != null) {
            try { startForegroundService(new Intent(this, SessionService.class).setAction("refresh-usage")); }
            catch (Exception ignored) {}
        }
        LinearLayout card = ui.vertical();
        card.setPadding(ui.dp(18), ui.dp(16), ui.dp(18), ui.dp(16));
        card.setBackground(ui.cardSurface(37, 37, 39, 24));
        TextView title = ui.text("今日 Token 消耗", 17, ui.foreground);
        title.setTypeface(null, Typeface.BOLD);
        card.addView(title);
        usageSummary = ui.text("", 12, ui.accent);
        usageSummary.setPadding(0, ui.dp(8), 0, ui.dp(10));
        card.addView(usageSummary);

        ScrollView listScroll = new ScrollView(this);
        listScroll.setVerticalScrollBarEnabled(true);
        usageBreakdown = ui.vertical();
        listScroll.addView(usageBreakdown);
        int maxListHeight = Math.min(ui.dp(340), (int) (getResources().getDisplayMetrics().heightPixels * 0.48));
        card.addView(listScroll, new LinearLayout.LayoutParams(-1, maxListHeight));

        usageUpdated = ui.text("", 11, ui.muted);
        usageUpdated.setPadding(0, ui.dp(10), 0, 0);
        card.addView(usageUpdated);
        card.addView(ui.text("默认统计今日消耗；自动路由未指定供应商时按模型汇总。", 11, ui.muted));
        fillUsageDetails(visibleUsage(), currentState != null && currentState.optBoolean("online"));
        View anchor = usageBadge != null && usageBadge.getVisibility() == View.VISIBLE ? usageBadge : usageRings;
        int popupWidth = Math.min(ui.dp(336), getResources().getDisplayMetrics().widthPixels - ui.dp(24));
        usagePopup = AnchoredMenu.show(this, anchor, card, popupWidth, false);
        usagePopup.setOnDismissListener(() -> {
            usagePopup = null;
            usageSummary = null;
            usageBreakdown = null;
            usageUpdated = null;
        });
    }

    private View toolCard(JSONObject tool, String key) {
        LinearLayout card = ui.vertical();
        card.setPadding(ui.dp(12), ui.dp(4), ui.dp(12), ui.dp(8));
        card.setBackground(ui.rounded(ui.surface(29, 29, 29), 12));

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setMinimumHeight(ui.dp(46));
        header.setBackground(ui.pressable(ui.rounded(Color.TRANSPARENT, 10), 10, false));
        ImageView arrow = new ImageView(this);
        arrow.setImageDrawable(new UiIcon("next", ui.muted));
        header.addView(arrow, new LinearLayout.LayoutParams(ui.dp(16), ui.dp(16)));

        String state = tool.optString("status");
        String label = "inProgress".equals(state) ? "进行中"
            : "failed".equals(state) ? "失败"
            : "completed".equals(state) ? "已完成"
            : "declined".equals(state) ? "已拒绝" : "";
        String fallbackTitle = "commandExecution".equals(tool.optString("toolType")) ? "执行命令"
            : "fileChange".equals(tool.optString("toolType")) ? "修改文件" : "工具调用";
        TextView title = ui.text(tool.optString("title", fallbackTitle) + (label.isEmpty() ? "" : " · " + label), 13, ui.muted);
        title.setTextIsSelectable(false);
        title.setPadding(ui.dp(10), ui.dp(8), 0, ui.dp(8));
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        card.addView(header);

        LinearLayout details = ui.vertical();
        boolean expanded = expandedTools.contains(key);
        if (expanded) fillToolDetails(details, tool);
        details.setVisibility(expanded ? View.VISIBLE : View.GONE);
        arrow.setRotation(expanded ? 90 : 0);
        card.addView(details);

        header.setContentDescription((expanded ? "收起工具：" : "展开工具：") + title.getText());
        header.setOnClickListener(v -> {
            scroll.contentWillChange();
            boolean open = details.getVisibility() != View.VISIBLE;
            if (open) {
                expandedTools.add(key);
                if (details.getChildCount() == 0) fillToolDetails(details, tool);
            } else {
                expandedTools.remove(key);
            }
            details.setVisibility(open ? View.VISIBLE : View.GONE);
            arrow.setRotation(open ? 90 : 0);
            header.setContentDescription((open ? "收起工具：" : "展开工具：") + title.getText());
        });
        return card;
    }

    private void fillToolDetails(LinearLayout details, JSONObject tool) {
        String input = tool.optString("input");
        String output = tool.optString("output");
        if (!input.isEmpty()) toolText(details, "输入", input);
        if (!output.isEmpty()) toolText(details, "输出", output);
        if (tool.has("exitCode")) details.addView(ui.text("退出码 " + tool.optInt("exitCode"), 12, ui.muted));
        if (tool.optBoolean("truncated")) details.addView(ui.text("内容较长，完整记录请在电脑查看。", 12, ui.muted));
        chatFiles.add(details, tool.optJSONArray("files"), currentThread.optString("id"), api);
        if (details.getChildCount() == 0) details.addView(ui.text("当前工具未提供更多详情。", 12, ui.muted));
    }

    private View toolGroup(ChatRows.Row row) {
        LinearLayout card = ui.vertical();
        card.setPadding(ui.dp(8), ui.dp(4), ui.dp(8), ui.dp(6));
        card.setBackground(ui.palette.dark ? ui.rounded(ui.surface(29, 29, 29), 12) : ui.cardSurface(29, 29, 29, 12));
        JSONArray tools = row.data.optJSONArray("items");
        int count = tools == null ? 0 : tools.length();
        int running = 0;
        int failed = 0;
        for (int i = 0; i < count; i++) {
            String state = tools.optJSONObject(i).optString("status");
            if ("inProgress".equals(state)) running++;
            if ("failed".equals(state)) failed++;
        }
        String label = "工具调用 · " + count + " 项"
            + (running > 0 ? " · " + running + " 项进行中" : failed > 0 ? " · " + failed + " 项失败" : "");
        TextView header = ui.text("", 13, ui.muted);
        header.setTextIsSelectable(false);
        header.setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(12));
        header.setMinHeight(ui.dp(48));
        header.setBackground(ui.pressable(ui.rounded(Color.TRANSPARENT, 10), 10, false));
        card.addView(header);

        LinearLayout details = ui.vertical();
        card.addView(details);
        Runnable fill = () -> {
            if (details.getChildCount() > 0 || tools == null) return;
            for (int i = 0; i < tools.length(); i++) {
                JSONObject tool = tools.optJSONObject(i);
                details.addView(toolCard(tool, row.key + ":" + tool.optString("id", "tool-" + i)));
            }
        };
        boolean open = expandedTools.contains(row.key);
        if (open) fill.run();
        details.setVisibility(open ? View.VISIBLE : View.GONE);
        header.setText((open ? "⌄  " : "›  ") + label);
        header.setContentDescription((open ? "收起工具调用" : "展开工具调用") + "，共 " + count + " 项");
        header.setOnClickListener(v -> {
            scroll.contentWillChange();
            boolean expand = details.getVisibility() != View.VISIBLE;
            if (expand) {
                expandedTools.add(row.key);
                fill.run();
            } else {
                expandedTools.remove(row.key);
            }
            details.setVisibility(expand ? View.VISIBLE : View.GONE);
            header.setText((expand ? "⌄  " : "›  ") + label);
            header.setContentDescription((expand ? "收起工具调用" : "展开工具调用") + "，共 " + count + " 项");
        });
        return card;
    }

    private void applyRows(List<ChatRows.Row> rows) {
        if (chatAdapter == null || currentThread == null) return;
        List<ChatRows.Row> transcript = new ArrayList<>();
        for (ChatRows.Row row : rows) {
            if (!"question".equals(row.type)) transcript.add(row);
        }
        String chat = currentThread.optString("id");
        boolean switched = !chat.equals(displayedChat);
        if (!switched && chatAdapter.matches(transcript)) return;
        if (switched) chatAdapter.clearRichCache();
        scroll.contentWillChange();
        displayedChat = chat;
        chatAdapter.replace(transcript);
        updateJumpRail();
        if (switched) scroll.showLatest();
    }

    private void updateLatestJump() {
        if (latestJump == null || scroll == null || chatAdapter == null) return;
        View last = scroll.getChildAt(scroll.getChildCount() - 1);
        boolean bottom = scroll.followingResize()
            || chatAdapter.getCount() == 0
            || (scroll.getLastVisiblePosition() >= chatAdapter.getCount() - 1
                && (last == null || last.getBottom() <= scroll.getHeight() - scroll.getPaddingBottom() + ui.dp(48)));
        latestJump.setVisibility(bottom ? View.GONE : View.VISIBLE);
    }

    private void jumpTo(String key) {
        dismissRailPreview();
        String lastUser = "";
        for (int i = chatAdapter.getCount() - 1; i >= 0; i--) {
            if ("user".equals(chatAdapter.getItem(i).type)) {
                lastUser = chatAdapter.getItem(i).key;
                break;
            }
        }
        if (key.equals(lastUser)) {
            scroll.showLatest();
            return;
        }
        for (int i = 0; i < chatAdapter.getCount(); i++) {
            if (chatAdapter.getItem(i).key.equals(key)) {
                scroll.showPosition(i, 0);
                return;
            }
        }
        ui.toast("这条记录已更新，请重新选择");
    }

    private void updateJumpRail() {
        if (!displayedChat.equals(railChat)) {
            jumpRail.cancel();
            modelPicker.dismiss();
            railChat = displayedChat;
        }
        List<ConversationRail.Entry> entries = new ArrayList<>();
        for (int i = 0; i < chatAdapter.getCount(); i++) {
            ChatRows.Row row = chatAdapter.getItem(i);
            if (!"user".equals(row.type)) continue;
            String reply = "";
            for (int j = i + 1; j < chatAdapter.getCount(); j++) {
                ChatRows.Row next = chatAdapter.getItem(j);
                if ("user".equals(next.type)) break;
                if ("message".equals(next.type)) {
                    reply = next.data.optString("text");
                    break;
                }
            }
            entries.add(new ConversationRail.Entry(row.key, ChatRows.displayText(row.data.optString("text")), reply, i));
        }
        jumpRail.entries(Collections.unmodifiableList(entries));
        highlightJumpRail(scroll.getFirstVisiblePosition());
    }

    private void highlightJumpRail(int first) {
        if (jumpRail == null) return;
        View child = scroll.getChildAt(0);
        float fraction = child == null || child.getHeight() == 0
            ? 0
            : Math.max(0, Math.min(1, (scroll.getPaddingTop() - child.getTop()) / (float) child.getHeight()));
        jumpRail.activePosition(first + fraction);
    }

    private void dismissRailPreview() {
        if (railPreview != null) {
            railPreview.dismiss();
            railPreview = null;
            railPreviewContent = "";
        }
    }

    private void showRailPreview(ConversationRail.Entry entry, int index, int count, float y) {
        if (railPreview == null) {
            LinearLayout preview = ui.vertical();
            preview.setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12));
            preview.setBackground(ui.cardSurface(43, 43, 43, 16));
            railPreviewTitle = ui.text("", 12, ui.muted);
            railPreviewTitle.setTextIsSelectable(false);
            preview.addView(railPreviewTitle);
            railPreviewPrompt = ui.text("", 14, ui.foreground);
            railPreviewPrompt.setMaxLines(3);
            railPreviewPrompt.setEllipsize(TextUtils.TruncateAt.END);
            railPreviewPrompt.setTextIsSelectable(false);
            preview.addView(railPreviewPrompt);
            railPreviewReply = ui.text("", 12, ui.muted);
            railPreviewReply.setMaxLines(3);
            railPreviewReply.setEllipsize(TextUtils.TruncateAt.END);
            railPreviewReply.setTextIsSelectable(false);
            preview.addView(railPreviewReply);
            railPreview = new PopupWindow(
                preview,
                Math.min(ui.dp(330), getResources().getDisplayMetrics().widthPixels - ui.dp(64)),
                -2,
                false
            );
            railPreview.setTouchable(false);
            railPreview.setInputMethodMode(PopupWindow.INPUT_METHOD_NOT_NEEDED);
            railPreview.setBackgroundDrawable(ui.cardSurface(43, 43, 43, 16));
            railPreview.setElevation(ui.dp(8));
        }
        View panel = railPreview.getContentView();
        String content = entry.key + ":" + index + ":" + count + ":" + entry.prompt + ":" + entry.response;
        if (!content.equals(railPreviewContent)) {
            railPreviewContent = content;
            railPreviewTitle.setText((index + 1) + " / " + count + " 条提问 · 松手定位 · 左滑取消快速定位");
            railPreviewPrompt.setText(entry.prompt.substring(0, Math.min(500, entry.prompt.length())));
            railPreviewReply.setText(entry.response.substring(0, Math.min(500, entry.response.length())));
            railPreviewReply.setVisibility(entry.response.isEmpty() ? View.GONE : View.VISIBLE);
            panel.measure(
                View.MeasureSpec.makeMeasureSpec(railPreview.getWidth(), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(getResources().getDisplayMetrics().heightPixels, View.MeasureSpec.AT_MOST)
            );
        }
        int[] railLocation = new int[2];
        jumpRail.getLocationInWindow(railLocation);
        int height = panel.getMeasuredHeight();
        int left = Math.max(ui.dp(8), railLocation[0] - railPreview.getWidth() - ui.dp(8));
        int top = Math.max(railLocation[1], Math.min(railLocation[1] + jumpRail.getHeight() - height, (int) (railLocation[1] + y - height / 2f)));
        if (!railPreview.isShowing()) {
            railPreview.setAnimationStyle(0);
            railPreview.showAtLocation(root, Gravity.TOP | Gravity.LEFT, left, top);
            panel.setAlpha(0);
            panel.animate().alpha(1).setDuration(100).start();
        } else {
            railPreview.update(left, top, railPreview.getWidth(), height);
        }
    }

    private void jumpDialog() {
        List<ChatRows.Row> users = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        for (int i = 0; i < chatAdapter.getCount(); i++) {
            ChatRows.Row row = chatAdapter.getItem(i);
            if ("user".equals(row.type)) {
                users.add(row);
                labels.add(users.size() + ". " + ChatRows.navigationText(row.data));
            }
        }
        Dialog drawer = ui.fullscreenDialog();
        LinearLayout panel = ui.panel(drawer, "快捷定位 · 已加载记录");
        panel.setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12));

        ListView list = new ListView(this);
        list.setDividerHeight(0);
        list.setAdapter(new ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, labels) {
            @Override public View getView(int position, View reused, ViewGroup parent) {
                TextView view = (TextView) super.getView(position, reused, parent);
                view.setTextColor(ui.foreground);
                view.setTextSize(14);
                view.setMaxLines(2);
                view.setEllipsize(TextUtils.TruncateAt.END);
                view.setPadding(ui.dp(12), ui.dp(14), ui.dp(12), ui.dp(14));
                view.setBackground(ui.pressable(ui.rounded(Color.TRANSPARENT, 12), 12, false));
                return view;
            }
        });
        panel.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
        list.setOnItemClickListener((parent, view, position, id) -> {
            jumpTo(users.get(position).key);
            drawer.dismiss();
        });
        Window window = drawer.getWindow();
        if (window != null) {
            window.setBackgroundDrawableResource(android.R.color.transparent);
            window.setGravity(Gravity.RIGHT);
            window.setLayout((int) (getResources().getDisplayMetrics().widthPixels * .86), -1);
        }
        drawer.show();
        int active = 0;
        for (int i = 0; i < users.size(); i++) {
            for (int j = 0; j <= scroll.getFirstVisiblePosition() && j < chatAdapter.getCount(); j++) {
                if (chatAdapter.getItem(j).key.equals(users.get(i).key)) active = i;
            }
        }
        list.setSelection(active);
    }

    private final class ChatAdapter extends android.widget.BaseAdapter {
        private final class Binding {
            final String key, signature, files, delivery;

            Binding(ChatRows.Row row, String signature) {
                this.key = row.key;
                this.signature = signature;
                this.files = String.valueOf(row.data.optJSONArray("files"));
                this.delivery = row.data.optString("delivery");
            }
        }

        private List<ChatRows.Row> rows = Collections.emptyList();
        private final Map<String, Long> ids = new HashMap<>();
        private final Map<String, RichMessageView> richCache = new java.util.LinkedHashMap<String, RichMessageView>(24, .75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<String, RichMessageView> eldest) {
                if (size() > 24) {
                    RichMessageView victim = eldest.getValue();
                    if (victim != null && victim.getParent() == null) victim.dispose();
                    return true;
                }
                return false;
            }
        };
        private long nextId;

        void clearRichCache() {
            for (RichMessageView view : new ArrayList<>(richCache.values())) {
                if (view != null) view.dispose();
            }
            richCache.clear();
        }

        boolean matches(List<ChatRows.Row> value) {
            if (value.size() != rows.size()) return false;
            for (int i = 0; i < value.size(); i++) {
                if (!value.get(i).key.equals(rows.get(i).key) || !value.get(i).signature.equals(rows.get(i).signature)) {
                    return false;
                }
            }
            return true;
        }

        void replace(List<ChatRows.Row> value) {
            rows = value;
            notifyDataSetChanged();
        }

        @Override public int getCount() { return rows.size(); }
        @Override public ChatRows.Row getItem(int position) { return rows.get(position); }
        @Override public long getItemId(int position) {
            String key = getItem(position).key;
            Long id = ids.get(key);
            if (id == null) {
                id = ++nextId;
                ids.put(key, id);
            }
            return id;
        }
        @Override public boolean hasStableIds() { return true; }
        @Override public boolean areAllItemsEnabled() { return false; }
        @Override public boolean isEnabled(int position) { return "question".equals(getItem(position).type); }
        @Override public int getViewTypeCount() { return 2; }
        @Override public int getItemViewType(int position) { return "question".equals(getItem(position).type) ? 1 : 0; }

        @Override public View getView(int position, View recycled, ViewGroup parent) {
            ChatRows.Row row = getItem(position);
            LinearLayout wrapper = recycled instanceof LinearLayout ? (LinearLayout) recycled : ui.vertical();
            String bound = row.key + ":" + row.signature + ":" + expandedTools.contains(row.key);
            Binding previous = wrapper.getTag() instanceof Binding ? (Binding) wrapper.getTag() : null;
            if (previous != null && bound.equals(previous.signature)) return wrapper;

            if (previous != null
                && "message".equals(row.type)
                && row.key.equals(previous.key)
                && previous.files.equals(String.valueOf(row.data.optJSONArray("files")))
                && previous.delivery.equals(row.data.optString("delivery"))
                && MessageBody.update(wrapper, ChatRows.displayText(row.data.optString("text")), row.data.optBoolean("streaming"))) {
                wrapper.setTag(new Binding(row, bound));
                return wrapper;
            }

            RichMessageView preserved = MessageBody.findRich(wrapper);
            if (preserved != null && richCache.containsValue(preserved)) {
                if (preserved.getParent() instanceof ViewGroup) ((ViewGroup) preserved.getParent()).removeView(preserved);
            }
            MessageBody.dispose(wrapper);
            wrapper.removeAllViews();
            wrapper.setTag(new Binding(row, bound));
            wrapper.setPadding(0, 0, 0, ui.dp(6));

            if ("tools".equals(row.type)) {
                wrapper.addView(toolGroup(row));
            } else if ("user".equals(row.type) || "message".equals(row.type)) {
                boolean isUser = "user".equals(row.type);
                String bodyText = isUser
                    ? (row.data.optString("text").isEmpty() ? "" : ChatRows.userText(row.data.optString("text")))
                    : ChatRows.displayText(row.data.optString("text"));
                wrapper.addView(bubble(isUser ? "" : row.key, bodyText, isUser, row.data.optJSONArray("files"), row.data.optString("delivery"), row.data.optBoolean("streaming"), !row.data.optString("queuedId").isEmpty()));
            } else if ("activity".equals(row.type)) {
                LinearLayout activity = ui.vertical();
                activity.addView(ui.text(row.data.optString("label", "正在思考…"), 13, ui.muted));
                String summary = row.data.optString("summary");
                if (!summary.isEmpty()) activity.addView(ui.text(summary, 13, ui.muted));
                wrapper.addView(activity);
            } else if ("question".equals(row.type)) {
                wrapper.addView(approvalAndQuestionUi.questionCard(row, currentThread.optString("id")));
            } else if ("approval".equals(row.type)) {
                JSONObject approval = row.data;
                String threadId = currentThread.optString("id");
                Button reviewButton = ui.button(
                    approval.optBoolean("submitting")
                        ? "审批已提交 · 等待确认"
                        : "查看并处理" + ("file".equals(approval.optString("kind")) ? "文件审批" : "命令审批")
                );
                reviewButton.setEnabled(!approval.optBoolean("submitting"));
                reviewButton.setOnClickListener(v -> approvalAndQuestionUi.reviewApproval(approval, threadId));
                wrapper.addView(reviewButton);
            } else if ("notice".equals(row.type)) {
                wrapper.addView(noticeCard(row.data));
            } else if ("turn_usage".equals(row.type)) {
                wrapper.addView(turnUsageCard(row.data));
            } else {
                TextView welcome = ui.text("一起把想法变成现实\n发送任务，继续电脑上的工作。", 20, ui.foreground);
                welcome.setPadding(ui.dp(8), ui.dp(90), ui.dp(8), ui.dp(32));
                wrapper.addView(welcome);
            }
            return wrapper;
        }
    }

    private void toolText(LinearLayout parent, String label, String value) {
        parent.addView(ui.text(label, 11, ui.muted));
        TextView body = ui.text(value, 12, ui.foreground);
        body.setTypeface(Typeface.MONOSPACE);
        body.setHorizontallyScrolling(true);
        HorizontalScrollView horizontal = new HorizontalScrollView(this);
        horizontal.addView(body);
        parent.addView(horizontal);
    }

    private View bubble(String key, String content, boolean user, JSONArray files, String delivery, boolean streaming, boolean queued) {
        LinearLayout card = ui.vertical();
        card.setPadding(ui.dp(14), ui.dp(8), ui.dp(14), ui.dp(10));
        card.setBackground(
            user
                ? ui.rounded(ui.surface(43, 43, 43), 20)
                : (ui.palette.dark ? ui.rounded(ui.surface(27, 27, 27), 20) : ui.cardSurface(27, 27, 27, 20))
        );
        if (!content.isEmpty()) {
            if (user) card.addView(ui.text(content, 16, ui.foreground));
            else {
                RichMessageView reusable = key.isEmpty() || chatAdapter == null ? null : chatAdapter.richCache.get(key);
                RichMessageView created = MessageBody.add(this, card, content, ui.foreground, ui.muted, streaming, reusable);
                if (created != null && !key.isEmpty() && chatAdapter != null && chatAdapter.richCache.get(key) != created) {
                    chatAdapter.richCache.put(key, created);
                }
            }
        }
        chatFiles.add(card, files, currentThread.optString("id"), api);
        if (!delivery.isEmpty()) {
            TextView state = ui.text(delivery, 11, queued ? ui.accent : ui.muted);
            state.setGravity(Gravity.END);
            if (queued) {
                state.setTextIsSelectable(false);
                state.setOnClickListener(v -> queueDialog());
                card.setOnClickListener(v -> queueDialog());
            }
            card.addView(state);
        }
        LinearLayout wrapper = ui.vertical();
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(user ? -2 : -1, -2);
        params.gravity = user ? Gravity.END : Gravity.START;
        params.setMargins(user ? ui.dp(32) : 0, ui.dp(10), user ? 0 : ui.dp(12), ui.dp(10));
        wrapper.addView(card, params);
        return wrapper;
    }

    private View noticeCard(JSONObject data) {
        boolean isError = data.optBoolean("error");
        LinearLayout card = ui.vertical();
        card.setPadding(ui.dp(14), ui.dp(10), ui.dp(14), ui.dp(10));
        GradientDrawable shape = ui.rounded(
            isError ? (palette.dark ? 0xff362224 : 0xfffdecea) : (palette.dark ? 0xff2b2a24 : 0xfff6f3e8),
            14
        );
        shape.setStroke(
            Math.max(1, ui.dp(1)),
            isError ? (palette.dark ? 0xff7a3438 : 0xffe5a8a6) : (palette.dark ? 0xff5a5544 : 0xffdcd3b8)
        );
        card.setBackground(shape);

        TextView title = ui.text(data.optString("title", "任务已停止"), 14, isError ? (palette.dark ? 0xffff9e99 : 0xffb3261e) : ui.foreground);
        title.setTypeface(null, Typeface.BOLD);
        title.setPadding(0, 0, 0, ui.dp(2));
        card.addView(title);

        String detail = data.optString("detail");
        if (!detail.isEmpty()) {
            TextView body = ui.text(detail, 13, ui.muted);
            body.setPadding(0, ui.dp(2), 0, 0);
            card.addView(body);
        }

        LinearLayout wrapper = ui.vertical();
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.setMargins(0, ui.dp(6), ui.dp(12), ui.dp(6));
        wrapper.addView(card, params);
        return wrapper;
    }

    private View turnUsageCard(JSONObject data) {
        LinearLayout card = ui.vertical();
        card.setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(8));
        GradientDrawable shape = ui.rounded(
            palette.dark ? 0xff162920 : 0xffedf9f3,
            12
        );
        shape.setStroke(
            Math.max(1, ui.dp(1)),
            palette.dark ? 0xff2b5c44 : 0xff9ed9b9
        );
        card.setBackground(shape);
        TextView text = ui.text(data.optString("summary"), 11, palette.dark ? 0xffb6e3ca : 0xff1f573b);
        text.setLineSpacing(ui.dp(2), 1.0f);
        card.addView(text);

        LinearLayout wrapper = ui.vertical();
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.setMargins(0, ui.dp(2), ui.dp(12), ui.dp(8));
        wrapper.addView(card, params);
        return wrapper;
    }

    private void beginVoiceInput() {
        if (composer == null || !composer.getText().toString().trim().isEmpty() || isSending()) return;
        voiceChat = selectedThreadId;
        voiceComputer = api == null ? "" : api.fingerprint;
        if (!VoiceModels.ready(this)) {
            openVoiceModels(true);
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            if (getPreferences(MODE_PRIVATE).getBoolean("microphoneAsked", false)
                && !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
                microphoneSettings();
                return;
            }
            getPreferences(MODE_PRIVATE).edit().putBoolean("microphoneAsked", true).apply();
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 207);
            return;
        }
        openVoiceInput();
    }

    private void openVoiceModels(boolean useAfter) {
        cancelVoice();
        if (voiceModels == null) voiceModels = new VoiceModels(this);
        voiceModels.open(useAfter ? () -> {
            if (visible && !isFinishing()) beginVoiceInput();
        } : null);
    }

    private void microphoneSettings() {
        Dialog dialog = ui.fullscreenDialog();
        LinearLayout page = ui.panel(dialog, "麦克风权限");
        TextView detail = ui.text(
            "语音输入需要麦克风权限。请在系统应用设置中将麦克风设为“仅在使用应用时允许”，返回后再次长按开始。\n\n"
                + "如果已允许仍无法录音，请检查系统麦克风访问开关，以及是否有其他应用正在占用麦克风。",
            15,
            ui.foreground
        );
        detail.setPadding(ui.dp(8), ui.dp(12), ui.dp(8), ui.dp(18));
        page.addView(detail);
        Button settings = ui.button("打开系统设置");
        page.addView(settings);
        settings.setOnClickListener(v -> {
            dialog.dismiss();
            try {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
            } catch (Exception error) {
                ui.toast("请在系统设置 → 应用 → Codex LAN → 权限中开启麦克风");
            }
        });
        Button back = ui.secondaryButton("暂不开启");
        page.addView(back);
        back.setOnClickListener(v -> dialog.dismiss());
        dialog.show();
    }

    private void cancelVoice() {
        if (speechInput != null) speechInput.cancel();
        voiceStatus = "";
    }

    private void openVoiceInput() {
        if (api == null
            || !voiceComputer.equals(api.fingerprint)
            || !voiceChat.equals(selectedThreadId)
            || composer == null
            || !composer.getText().toString().trim().isEmpty()) {
            return;
        }
        final String chat = voiceChat;
        final String computer = voiceComputer;
        cancelVoice();
        if (speechInput == null) speechInput = new SpeechInput(this);
        speechInput.start(new SpeechInput.Listener() {
            @Override public void text(String value) {
                if (isDestroyed() || api == null || !computer.equals(api.fingerprint)) return;
                drafts.put(chat, value);
                if (chat.equals(selectedThreadId) && composer != null) {
                    voiceUpdating = true;
                    try {
                        composer.setText(value);
                        composer.setSelection(composer.length());
                    } finally {
                        voiceUpdating = false;
                    }
                    setButtons(currentThread != null && currentThread.optBoolean("ready"));
                }
            }
            @Override public void status(String value) {
                voiceStatus = value;
                if (!isDestroyed()) setButtons(currentThread != null && currentThread.optBoolean("ready"));
            }
            @Override public void ended() {
                voiceStatus = "";
                if (!isDestroyed()) setButtons(currentThread != null && currentThread.optBoolean("ready"));
            }
            @Override public void error(String value) {
                if (!isDestroyed()) ui.toast(value);
            }
        });
    }

    private void beginPolling() {
        beginPolling(false);
    }

    private void beginPolling(boolean refresh) {
        if (api == null) return;
        try {
            Intent intent = new Intent(this, SessionService.class);
            if (refresh) intent.setAction("refresh");
            if (!selectedThreadId.isEmpty()) intent.putExtra("threadId", selectedThreadId);
            startForegroundService(intent);
            if (SessionService.latest != null && api.fingerprint.equals(SessionService.latest.optString("computer"))) {
                render(SessionService.latest);
            }
            if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                && !getPreferences(MODE_PRIVATE).getBoolean("notificationAsked", false)) {
                getPreferences(MODE_PRIVATE).edit().putBoolean("notificationAsked", true).apply();
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 202);
            }
        } catch (Exception error) {
            status.setText("后台同步启动失败，请重新打开 App：" + error.getMessage());
        }
    }

    private void chooseChat() {
        if (currentState == null) {
            ui.toast("尚无聊天列表，请先连接电脑");
            return;
        }
        refreshCatalogNow();
        try {
            List<JSONObject> rows = ChatCatalog.rows(currentState);
            Dialog drawer = ui.fullscreenDialog();
            LinearLayout panel = ui.panel(drawer, "会话");

            LinearLayout searchBar = new LinearLayout(this);
            searchBar.setGravity(Gravity.CENTER_VERTICAL);
            searchBar.setPadding(ui.dp(14), 0, ui.dp(8), 0);
            searchBar.setBackground(ui.cardSurface(38, 38, 38, 24));
            ImageView searchIcon = new ImageView(this);
            searchIcon.setImageDrawable(new UiIcon("search", ui.muted));
            searchIcon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            searchBar.addView(searchIcon, new LinearLayout.LayoutParams(ui.dp(20), ui.dp(20)));

            EditText search = ui.field("搜索会话");
            search.setBackgroundColor(Color.TRANSPARENT);
            search.setPadding(ui.dp(10), ui.dp(12), ui.dp(4), ui.dp(12));
            search.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
            searchBar.addView(search, new LinearLayout.LayoutParams(0, ui.dp(48), 1));

            TextView clearSearch = ui.text("✕", 14, ui.muted);
            clearSearch.setTextIsSelectable(false);
            clearSearch.setGravity(Gravity.CENTER);
            clearSearch.setContentDescription("清空搜索");
            clearSearch.setVisibility(View.GONE);
            clearSearch.setOnClickListener(v -> search.setText(""));
            searchBar.addView(clearSearch, new LinearLayout.LayoutParams(ui.dp(36), ui.dp(40)));

            LinearLayout.LayoutParams searchSpacing = new LinearLayout.LayoutParams(-1, ui.dp(48));
            searchSpacing.topMargin = ui.dp(8);
            searchSpacing.bottomMargin = ui.dp(12);
            panel.addView(searchBar, searchSpacing);

            ChatFolders folders = new ChatFolders(
                this,
                rows,
                api == null ? "" : api.fingerprint,
                selectedThreadId,
                id -> {
                    drafts.put(selectedThreadId, composer.getText().toString());
                    selectedThreadId = id;
                    composer.setText(drafts.containsKey(id) ? drafts.get(id) : "");
                    try { render(currentState); } catch (Exception ignored) {}
                    beginPolling();
                    drawer.dismiss();
                },
                id -> {
                    drawer.dismiss();
                    createProjectChat(id);
                },
                this::showChatActions
            );
            panel.addView(folders, new LinearLayout.LayoutParams(-1, 0, 1));

            search.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int a, int c, int f) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                    clearSearch.setVisibility(s.length() > 0 ? View.VISIBLE : View.GONE);
                    folders.query(s.toString());
                }
                @Override public void afterTextChanged(Editable e) {}
            });

            ui.settingRow(panel, "设置", "电脑连接、EasyTier 与通知", () -> {
                drawer.dismiss();
                settingsDialogs.openSettings();
            });
            if (panel.getParent() instanceof ViewGroup) {
                ((ViewGroup) panel.getParent()).removeView(panel);
            }
            LinearLayout shell = new LinearLayout(this);
            shell.setOrientation(LinearLayout.HORIZONTAL);
            shell.setBackgroundColor(Color.TRANSPARENT);
            int drawerWidth = Math.min(getResources().getDisplayMetrics().widthPixels - ui.dp(52), ui.dp(380));
            panel.setClickable(true);
            shell.addView(panel, new LinearLayout.LayoutParams(drawerWidth, -1));
            View outside = new View(this);
            outside.setBackgroundColor(Color.argb(96, 0, 0, 0));
            outside.setContentDescription("关闭会话侧边栏");
            outside.setOnClickListener(v -> drawer.dismiss());
            shell.addView(outside, new LinearLayout.LayoutParams(0, -1, 1f));
            drawer.setContentView(shell);
            drawer.setCanceledOnTouchOutside(true);
            drawer.show();
            if (drawer.getWindow() != null) {
                drawer.getWindow().setBackgroundDrawableResource(android.R.color.transparent);
                drawer.getWindow().setLayout(-1, -1);
                drawer.getWindow().setGravity(Gravity.START);
            }
        } catch (Exception error) {
            ui.toast("聊天列表读取失败");
        }
    }

    private void createProjectChat(String base) {
        if (creatingChat) return;
        if (api == null || currentState == null || !currentState.optBoolean("online")) {
            ui.toast("请先连接电脑");
            return;
        }
        creatingChat = true;
        RemoteApi original = api;
        String operation = UUID.randomUUID().toString();
        ui.toast("正在创建新聊天…");
        worker.execute(() -> {
            RemoteApi channel = original.readChannel();
            try {
                JSONObject response = channel.call("POST", "/v1/threads/new", new JSONObject().put("baseThreadId", base), operation);
                runOnUiThread(() -> {
                    if (api != original || isDestroyed()) return;
                    drafts.put(selectedThreadId, composer == null ? "" : composer.getText().toString());
                    selectedThreadId = response.optString("id");
                    if (composer != null) composer.setText("");
                    try {
                        startForegroundService(
                            new Intent(this, SessionService.class)
                                .setAction(SessionService.ACTION_THREAD_CREATED)
                                .putExtra("createdThreadId", selectedThreadId)
                                .putExtra("name", response.optString("name", "新聊天"))
                                .putExtra("baseThreadId", base)
                        );
                    } catch (Exception ignored) {}
                    beginPolling(false);
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    if (api == original && !isDestroyed()) {
                        ui.toast("创建未确认，请先检查会话列表，避免重复创建：" + ui.error(e));
                    }
                });
            } finally {
                channel.cancel();
                runOnUiThread(() -> creatingChat = false);
            }
        });
    }

    private void showChatActions(JSONObject row, View anchor) {
        LinearLayout panel = ui.vertical();
        panel.setPadding(ui.dp(6), ui.dp(6), ui.dp(6), ui.dp(6));
        panel.setBackground(ui.cardSurface(43, 43, 43, 18));
        panel.setClipToOutline(true);
        PopupWindow[] popup = {null};
        boolean pinned = row.optBoolean("pinned");

        addChatMenuItem(panel, popup, "重命名", ui.foreground, () -> renameChatDialog(row));
        addChatMenuItem(panel, popup, pinned ? "取消置顶" : "置顶", ui.foreground, () -> pinChat(row, !pinned));
        addChatMenuItem(panel, popup, "导出 Markdown", ui.foreground, () -> exportChat(row));
        addChatMenuItem(panel, popup, "归档", ui.foreground, () -> confirmArchiveChat(row));
        addChatMenuItem(panel, popup, "删除", palette.dark ? 0xffff8a80 : 0xffc62828, () -> confirmDeleteChat(row));

        popup[0] = AnchoredMenu.below(this, anchor, panel, ui.dp(196));
    }

    private void addChatMenuItem(LinearLayout panel, PopupWindow[] popup, String label, int color, Runnable action) {
        TextView item = ui.text(label, 14, color);
        item.setTextIsSelectable(false);
        item.setGravity(Gravity.CENTER_VERTICAL);
        item.setPadding(ui.dp(14), 0, ui.dp(14), 0);
        item.setMinHeight(ui.dp(46));
        item.setBackground(ui.pressable(ui.rounded(Color.TRANSPARENT, 12), 12, false));
        item.setOnClickListener(v -> {
            if (popup[0] != null) popup[0].dismiss();
            action.run();
        });
        panel.addView(item, new LinearLayout.LayoutParams(-1, -2));
    }

    private void manageThread(String path, JSONObject payload, String successMessage, Runnable onSuccess) {
        if (api == null || currentState == null || !currentState.optBoolean("online")) {
            ui.toast("请先连接电脑");
            return;
        }
        RemoteApi original = api;
        String operation = UUID.randomUUID().toString();
        worker.execute(() -> {
            RemoteApi channel = original.readChannel();
            try {
                channel.call("POST", path, payload, operation);
                runOnUiThread(() -> {
                    if (api != original || isDestroyed()) return;
                    ui.toast(successMessage);
                    onSuccess.run();
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    if (api == original && !isDestroyed()) ui.toast(ui.error(e));
                });
            } finally {
                channel.cancel();
            }
        });
    }

    private void renameChatDialog(JSONObject row) {
        String id = row.optString("id");
        LinearLayout container = ui.vertical();
        container.setPadding(ui.dp(20), ui.dp(8), ui.dp(20), 0);
        EditText input = ui.field("输入新的会话名称");
        input.setText(row.optString("name"));
        input.setSelection(input.getText().length());
        container.addView(input);

        new AlertDialog.Builder(this)
            .setTitle("重命名会话")
            .setView(container)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存", (dialog, which) -> {
                String nextName = input.getText().toString().trim();
                if (nextName.isEmpty() || nextName.length() > 80) {
                    ui.toast("请输入 1 到 80 个字符的会话名称");
                    return;
                }
                try {
                    manageThread(
                        "/v1/threads/rename",
                        new JSONObject().put("threadId", id).put("name", nextName),
                        "已重命名",
                        () -> notifyServiceRename(id, nextName)
                    );
                } catch (Exception e) {
                    ui.toast(ui.error(e));
                }
            })
            .show();
    }

    private void pinChat(JSONObject row, boolean pinned) {
        try {
            manageThread(
                "/v1/threads/pin",
                new JSONObject().put("threadId", row.optString("id")).put("pinned", pinned),
                pinned ? "已置顶" : "已取消置顶",
                this::refreshCatalogNow
            );
        } catch (Exception e) {
            ui.toast(ui.error(e));
        }
    }

    private void confirmArchiveChat(JSONObject row) {
        String id = row.optString("id");
        String title = row.optString("name", "该会话");
        new AlertDialog.Builder(this)
            .setTitle("归档会话")
            .setMessage("确定归档“" + title + "”吗？归档后可在电脑 Codex 的已归档列表中查看。")
            .setNegativeButton("取消", null)
            .setPositiveButton("归档", (dialog, which) -> {
                try {
                    manageThread(
                        "/v1/threads/archive",
                        new JSONObject().put("threadId", id),
                        "已归档",
                        () -> handleThreadRemoved(id)
                    );
                } catch (Exception e) {
                    ui.toast(ui.error(e));
                }
            })
            .show();
    }

    private void confirmDeleteChat(JSONObject row) {
        String id = row.optString("id");
        String title = row.optString("name", "该会话");
        new AlertDialog.Builder(this)
            .setTitle("删除会话")
            .setMessage("确定永久删除“" + title + "”吗？删除后无法恢复。")
            .setNegativeButton("取消", null)
            .setPositiveButton("删除", (dialog, which) -> {
                try {
                    manageThread(
                        "/v1/threads/delete",
                        new JSONObject().put("threadId", id),
                        "已删除",
                        () -> handleThreadRemoved(id)
                    );
                } catch (Exception e) {
                    ui.toast(ui.error(e));
                }
            })
            .show();
    }

    private void handleThreadRemoved(String id) {
        drafts.remove(id);
        if (id.equals(selectedThreadId)) {
            JSONArray catalog = currentState == null ? null : currentState.optJSONArray("catalog");
            JSONArray fallback = catalog != null && catalog.length() > 0
                ? catalog
                : (currentState == null ? null : currentState.optJSONArray("threads"));
            selectedThreadId = MobileState.replacementSelection(fallback, id);
            if (composer != null) composer.setText(drafts.containsKey(selectedThreadId) ? drafts.get(selectedThreadId) : "");
        }
        if (api != null) {
            try {
                startForegroundService(
                    new Intent(this, SessionService.class)
                        .setAction(SessionService.ACTION_THREAD_REMOVED)
                        .putExtra("removedThreadId", id)
                );
            } catch (Exception ignored) {}
        }
    }

    private void notifyServiceRename(String id, String nextName) {
        if (api == null) return;
        try {
            startForegroundService(
                new Intent(this, SessionService.class)
                    .setAction(SessionService.ACTION_THREAD_RENAMED)
                    .putExtra("renamedThreadId", id)
                    .putExtra("name", nextName)
            );
        } catch (Exception ignored) {}
    }

    private void refreshCatalogNow() {
        if (api == null) return;
        try {
            startForegroundService(new Intent(this, SessionService.class).setAction(SessionService.ACTION_REFRESH_CATALOG));
        } catch (Exception ignored) {}
    }

    private JSONObject findStateThread(String id) {
        JSONArray threads = currentState == null ? null : currentState.optJSONArray("threads");
        if (threads == null) return null;
        for (int i = 0; i < threads.length(); i++) {
            JSONObject item = threads.optJSONObject(i);
            if (item != null && id.equals(item.optString("id"))) return item;
        }
        return null;
    }

    private void exportChat(JSONObject row) {
        String id = row.optString("id");
        JSONObject cached = findStateThread(id);
        boolean online = api != null && currentState != null && currentState.optBoolean("online");
        if (!online) {
            if (cached == null) {
                ui.toast("暂无可导出的本地记录，请先连接电脑");
                return;
            }
            presentExportDialog(cached);
            return;
        }
        RemoteApi original = api;
        ui.toast("正在准备导出…");
        worker.execute(() -> {
            RemoteApi channel = original.readChannel();
            JSONObject source = cached;
            try {
                String path = "/v1/history?threadId=" + java.net.URLEncoder.encode(id, "UTF-8") + "&limit=50";
                JSONObject fetched = channel.call("GET", path, null, null).getJSONObject("thread");
                if (fetched.optString("name").isEmpty() && !row.optString("name").isEmpty()) {
                    fetched.put("name", row.optString("name"));
                }
                int cachedTurns = cached != null && cached.optJSONArray("turns") != null ? cached.optJSONArray("turns").length() : 0;
                int fetchedTurns = fetched.optJSONArray("turns") != null ? fetched.optJSONArray("turns").length() : 0;
                source = cached != null && cached.optBoolean("ready") && cachedTurns >= fetchedTurns ? cached : fetched;
            } catch (Exception e) {
                if (source == null) {
                    runOnUiThread(() -> {
                        if (api == original && !isDestroyed()) ui.toast(ui.error(e));
                    });
                    return;
                }
            } finally {
                channel.cancel();
            }
            JSONObject finalThread = source;
            runOnUiThread(() -> {
                if (api == original && !isDestroyed()) presentExportDialog(finalThread);
            });
        });
    }

    private void presentExportDialog(JSONObject thread) {
        try {
            String title = thread.optString("name", "Codex 会话");
            String filename = ChatExport.filename(thread);
            String markdown = ChatExport.markdown(thread);
            String[] choices = {"保存到本地", "分享文件", "复制 Markdown"};
            new AlertDialog.Builder(this)
                .setTitle("导出“" + title + "”")
                .setItems(choices, (dialog, which) -> {
                    if (which == 2) {
                        ClipboardManager clipboard = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                        if (clipboard != null) {
                            clipboard.setPrimaryClip(ClipData.newPlainText(title, markdown));
                            ui.toast("已复制 Markdown");
                        }
                        return;
                    }
                    worker.execute(() -> {
                        try {
                            File exported = chatFiles.writeExport(filename, markdown);
                            runOnUiThread(() -> {
                                if (isDestroyed()) return;
                                if (which == 0) chatFiles.saveFile(exported);
                                else chatFiles.shareFile(exported, title);
                            });
                        } catch (Exception e) {
                            runOnUiThread(() -> {
                                if (!isDestroyed()) ui.toast(ui.error(e));
                            });
                        }
                    });
                })
                .setNegativeButton("关闭", null)
                .show();
        } catch (Exception e) {
            ui.toast(ui.error(e));
        }
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == 207) {
            if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) openVoiceInput();
            else if (!shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) microphoneSettings();
            else ui.toast("未开启麦克风权限，可继续键盘输入，长按可重试");
            return;
        }
        if (request == 201) connection.prepareEasyTier();
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (attachments != null && attachments.result(request, result, data)) return;
        if (chatFiles.saveResult(request, result, data)) return;
        if (appUpdates != null && appUpdates.activityResult(request)) return;
        if (connection.handleActivityResult(request, result, data)) return;
        if (request == 206) {
            restoreVpnPermission = false;
            if (result == RESULT_OK) startForegroundService(new Intent(this, EasyTierVpnService.class));
            else ui.toast("VPN 未授权，可在 EasyTier 设置中重新连接");
        }
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        reloadNetworkConnection();
        if (Intent.ACTION_MAIN.equals(intent.getAction()) && intent.hasCategory(Intent.CATEGORY_LAUNCHER)) {
            showLaunchAnimation();
            appUpdates.launch();
        }
        connection.refreshPairingUi();
        String id = intent.getStringExtra("threadId");
        if (id != null && !id.isEmpty() && !id.equals(selectedThreadId)) {
            if (composer != null) drafts.put(selectedThreadId, composer.getText().toString());
            selectedThreadId = id;
            if (composer != null) composer.setText(drafts.containsKey(id) ? drafts.get(id) : "");
        }
        if (api != null) beginPolling(false);
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        out.putBoolean("connectionGuideVisible", connectionGuideVisible);
        out.putBoolean("pairingInProgress", PairingCoordinator.busy() || connection.hasPairingUi());
        if (api != null && composer != null) drafts.put(selectedThreadId, composer.getText().toString());
        out.putString("selectedChat", selectedThreadId);
        out.putStringArrayList("draftIds", new ArrayList<>(drafts.keySet()));
        out.putStringArrayList("draftValues", new ArrayList<>(drafts.values()));
        super.onSaveInstanceState(out);
    }

    private void reloadNetworkConnection() {
        try {
            JSONObject saved = storage.load();
            if (saved == null) return;
            if (api == null || (api.fingerprint.equals(saved.optString("fingerprint")) && !ConnectionProfile.matches(saved, api.address, api.fingerprint, api.token))) {
                if (api != null) api.cancel();
                api = new RemoteApi(saved.getString("address"), saved.getString("fingerprint"), saved.getString("token"));
                generation++;
                if (connectionGuideVisible && !PairingCoordinator.busy()) {
                    connectionGuideVisible = false;
                    chatPage();
                }
            }
        } catch (Exception ignored) {}
    }

    @Override protected void onStart() {
        super.onStart();
        visible = true;
        reloadNetworkConnection();
        if (appUpdates != null) appUpdates.resume();
        IntentFilter filter = new IntentFilter(SessionService.UPDATE);
        filter.addAction(PairingCoordinator.UPDATE);
        filter.addAction(SessionService.USAGE_UPDATE);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(updates, filter, RECEIVER_NOT_EXPORTED);
        else registerReceiver(updates, filter);
        connection.refreshPairingUi();
        if (api != null) {
            restoreSavedNetwork();
            beginPolling(false);
        }
        renderHandler.post(themeClock);
    }

    @Override protected void onPause() {
        cancelVoice();
        View focused = getCurrentFocus();
        if (focused != null) {
            InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(focused.getWindowToken(), 0);
            focused.clearFocus();
        }
        if (root != null) root.requestFocus();
        super.onPause();
    }

    @Override protected void onPostResume() {
        super.onPostResume();
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        if (root != null) root.requestFocus();
    }

    @Override protected void onStop() {
        cancelVoice();
        renderHandler.removeCallbacks(themeClock);
        if (!restoreVpnPermission) networkRestoreAttempted = false;
        visible = false;
        generation++;
        unregisterReceiver(updates);
        if (api != null) {
            getPreferences(MODE_PRIVATE).edit().putString("selected:" + api.fingerprint, selectedThreadId).apply();
            api.cancel();
        }
        commands.clear();
        for (RemoteApi channel : commandChannels.values()) channel.cancel();
        commandChannels.clear();
        dismissRailPreview();
        modelPicker.onStop();
        connection.dismissPopups();
        if (usagePopup != null) {
            usagePopup.dismiss();
            usagePopup = null;
            usageSummary = null;
            usageBreakdown = null;
            usageUpdated = null;
        }
        if (jumpRail != null) jumpRail.cancel();
        super.onStop();
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused && appUpdates != null) appUpdates.focus();
    }

    @Override public void startActivityForResult(Intent intent, int request, Bundle options) {
        if (appUpdates != null) appUpdates.external();
        try {
            super.startActivityForResult(intent, request, options);
        } catch (RuntimeException e) {
            if (appUpdates != null) appUpdates.navigationFailed();
            throw e;
        }
    }

    @Override protected void onDestroy() {
        if (attachments != null) attachments.close();
        RichMessageView.release(this);
        cancelVoice();
        if (speechInput != null) speechInput.destroy();
        if (voiceModels != null) voiceModels.close();
        if (connection != null) connection.close();
        if (settingsDialogs != null) settingsDialogs.close();
        if (modelPicker != null) modelPicker.onStop();
        generation++;
        renderRevision++;
        renderHandler.removeCallbacks(prepareRows);
        renderHandler.removeCallbacks(flushRows);
        renderWorker.shutdownNow();
        chatFiles.close();
        if (appUpdates != null) appUpdates.close();
        if (api != null) api.cancel();
        worker.shutdownNow();
        UiPalette.release(this);
        super.onDestroy();
    }
}
