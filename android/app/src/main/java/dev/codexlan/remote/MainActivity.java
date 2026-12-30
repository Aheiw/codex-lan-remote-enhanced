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
import android.os.SystemClock;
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
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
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
    private static final int REQUEST_EXPORT_DIAGNOSTICS = 210;
    static int safeListPosition(int position, int size) {
        return position >= 0 && position < size ? position : -1;
    }
    private final ExecutorService worker = Executors.newFixedThreadPool(3);
    private final ExecutorService submissions = Executors.newFixedThreadPool(2);
    private final ExecutorService historyWorker = Executors.newSingleThreadExecutor();
    private RemoteApi olderChannel;
    private JSONObject olderPage;
    private String historyKey="",olderCursor="";
    private boolean historyEnd,historyFailed,historyRebased;
    private TextView historyNotice;
    private ChatFiles chatFiles;
    void openCachedTransfer(File local,JSONArray source){chatFiles.openCached(local,source);}
    void retryDownload(JSONObject row){
        if(api==null||!DownloadRecord.matches(row,api.fingerprint)){
            ui.toast("请先连接原来的电脑再重试");
            return;
        }
        chatFiles.openLink(api,row.optString("chat"),row);
    }
    void openUpload(String id){attachments.openUpload(id);}
    private AppUpdates appUpdates;
    private UiPalette palette;
    private UiKit ui;
    private MessageActions messageActions;
    private SecureSession storage;
    private RemoteApi api;
    private volatile int generation;
    private boolean visible;
    private boolean connectionGuideVisible;

    private ConnectionController connection;
    private ModelPickerController modelPicker;
    private SettingsDialogs settingsDialogs;
    private Dialog conversationDrawer;
    private AlertDialog contextDialog;
    private final WorkspaceCatalog workspaceCatalog = new WorkspaceCatalog();
    private WorkspacePicker activeWorkspacePicker;
    private boolean creatingWorkspace;
    private final SidebarStatus sidebarStatus = SessionService.sidebarStatus;
    private SplitHost split;
    private TextView access;
    private TextView usageStrip;
    private boolean planPromptActive;
    private PromptManagerDialog promptManager;
    private ApprovalAndQuestionUi approvalAndQuestionUi;

    private LaunchAnimationView launchAnimation;
    private LinearLayout root;
    private TextView status;
    private ProgressBar connectionProgress;
    private ComposerStatusView sendStatus;
    private static final int SHORT_QUOTA_COLOR = 0xff30d158;
    private static final int LONG_QUOTA_COLOR = 0xff0a84ff;
    private TextView usageBadge;
    private GradientDrawable connectionDot;
    private PopupWindow usagePopup;
    private TextView usageSummary, usageUpdated;
    private LinearLayout usageBreakdown;
    private LinearLayout usageScopeRow, usageGroupRow;
    private Button usageTokensBtn, usageBalanceBtn;
    private Button usageAllTodayBtn, usageChatTodayBtn, usageChatTotalBtn;
    private Button usageByProviderBtn, usageByModelBtn;
    private String usageMode = UsagePresentation.VIEW_TOKENS;
    private ComposerEditText composer;
    private TaskPanel taskPanel;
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
    private final Map<String, Boolean> summaryChoices = new HashMap<>();
    private final Map<String, Boolean> processChoices = new HashMap<>();
    // Only row identities and progress survive recycling, never WebViews or message bodies.
    private final Map<String, Integer> revealed = new java.util.LinkedHashMap<>(128, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Integer> entry) {
            return size() > 512;
        }
    };
    private TextDrafts drafts;
    private boolean displayingDraft;
    private final Runnable saveDrafts = () -> { if (drafts != null) drafts.flush(); };
    private SentMessages sentMessages = new SentMessages();
    private JSONObject currentThread;
    private TranscriptListView scroll;
    private TranscriptSearchBar transcriptSearch;
    private InlineQuestionsView questionArea;
    private LinearLayout questionContent;
    private String questionSignature = "", questionChat = "";
    private int questionGeneration = -1;
    private ChatAdapter chatAdapter;

    private final ExecutorService renderWorker = Executors.newSingleThreadExecutor();
    private ChatRows.History rowHistory;
    private final Handler renderHandler = new Handler(Looper.getMainLooper());
    private int renderRevision;
    private final RenderGate renderGate = new RenderGate();
    private boolean listScrolling;
    private record PreparedRows(List<ChatRows.Row> rows, JSONObject thread, int pages) {}
    private PreparedRows deferredRows;
    private int deferredSelectionGeneration = -1;
    private int deferredFirst, deferredTop;
    private final Runnable flushRows = this::flushRowsWhenStill;
    private String displayedChat = "";
    private String displayedComputer = "";
    private final ReadingPositions readingPositions = new ReadingPositions();
    private ReadingPositions.Restore navigation;
    private int historyPages, displayedPages;
    private String lastViewedChat = "", previousViewedChat = "";

    private final CommandTracker commands = new CommandTracker();
    private final Map<String, RemoteApi> commandChannels = new HashMap<>();
    private final Map<String, ModelChange> modelChanges = new HashMap<>();
    private final SimpleDateFormat usageResetFormat = new SimpleDateFormat("M月d日 HH:mm", Locale.CHINA);
    private final SimpleDateFormat usageTimeFormat = new SimpleDateFormat("HH:mm", Locale.CHINA);
    private JSONObject currentState;
    private String selectedThreadId = "";
    private Button selectChat;
    private TextView queueChip;
    private boolean voiceReady;
    private String pendingVpnMode = "";
    private boolean networkRestoreAttempted;
    private boolean firstForeground = true;
    private long creationChoice = -1;
    private boolean creationAcknowledged;
    private boolean pendingSelectionCheck;
    private long chatChoice;
    private String openingChat = "";
    private String diagnosticSelectedChat = "";

    void saveVisual(String name, String base64) {
        chatFiles.saveGenerated(name, base64);
    }

    void openRemoteImage(String url) {
        chatFiles.remoteImage(url);
    }

    void loadPicture(String chat, JSONObject file, java.util.function.BiConsumer<String, String> ready) {
        if (api != null && currentThread != null && chat.equals(currentThread.optString("id"))) {
            chatFiles.loadPicture(api, chat, file, ready);
        } else {
            ready.accept(null, null);
        }
    }

    void openChatFile(String chat, JSONObject file) {
        if (file == null || currentThread == null || !chat.equals(currentThread.optString("id"))) {
            ui.toast("这条消息还没有可下载的文件，请同步后重试");
            return;
        }
        if (api == null) {
            ui.toast("连接电脑后可打开文件");
            return;
        }
        chatFiles.openLink(api, chat, file);
    }

    private boolean isSending() {
        return (creationChoice == chatChoice && !creationAcknowledged) || commands.pending(selectedThreadId);
    }

    private final Runnable prepareRows = () -> {
        final JSONObject thread = currentThread;
        final int revision = renderRevision;
        final int selectionGeneration = renderGate.selectionGeneration();
        if (thread == null || !visible || isDestroyed() || !renderGate.begin()) return;
        final ChatAdapter page = chatAdapter;
        final JSONObject older=olderPage;
        final int pages = historyPages;
        final SentMessages messages = sentMessages;
        if (rowHistory == null) rowHistory = new ChatRows.History();
        final ChatRows.History history = rowHistory;
        final String chat = thread.optString("id");
        renderWorker.execute(() -> {
            try {
                long renderStarted = SystemClock.elapsedRealtime();
                JSONObject transcript = messages.project(thread, older);
                List<ChatRows.Row> rows = ProcessRows.prepare(ChatRows.build(transcript, history));
                Diagnostics.recordPhase("render.build_rows", SystemClock.elapsedRealtime() - renderStarted);
                runOnUiThread(() -> {
                    boolean samePage = !isDestroyed()
                        && visible
                        && page == chatAdapter
                        && messages == sentMessages
                        && currentThread != null
                        && chat.equals(currentThread.optString("id"));
                    // Apply a completed same-chat result even if a newer snapshot is
                    // pending. Otherwise a busy stream can starve the UI forever.
                    if (renderGate.complete(revision, selectionGeneration, samePage)) {
                        PreparedRows prepared = new PreparedRows(rows, thread, pages);
                        if (listScrolling && chat.equals(displayedChat)) {
                            deferRows(prepared);
                        } else {
                            listScrolling = false;
                            deferredRows = null;
                            renderHandler.removeCallbacks(flushRows);
                            applyRows(prepared);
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
                if (selectedThreadId.equals(intent.getStringExtra("reloadedThreadId"))
                        && api.fingerprint.equals(intent.getStringExtra("computer"))) {
                    resetHistory(historyKey);
                }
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
        chatFiles = new ChatFiles(ui);
        messageActions = new MessageActions(ui, this::canEditHistory, this::editHistoryDialog);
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
                NetworkSettings.restoreMode(this, saved);
                api = new RemoteApi(saved.getString("address"), saved.getString("fingerprint"), saved.getString("token"));
            }
        } catch (Exception e) {
            ui.toast("暂时无法读取已保存的连接，请解锁手机后重试");
        }

        String launchThread = getIntent().getStringExtra("threadId");
        selectedThreadId = launchThread == null
            ? (api == null ? "" : getPreferences(MODE_PRIVATE).getString("selected:" + api.fingerprint, ""))
            : launchThread;

        attachments = new ComposeAttachments(ui, chatFiles, () -> api, () -> selectedThreadId, () -> {
            if (composer != null) setButtons(currentThread != null && currentThread.optBoolean("ready"));
        });

        initControllers();

        if (state != null) {
            attachments.restoreCameraState(state);
            chatFiles.restorePicker(state.getString("previewPickerId"));
            pendingVpnMode = state.getString("pendingVpnMode", "");
            if (api != null && api.fingerprint.equals(state.getString("selectedComputer"))) {
                selectedThreadId = state.getString("selectedChat", selectedThreadId);
            }
        }
        bindDrafts();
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

    private void bindDrafts() {
        if (api == null || drafts != null && drafts.computer.equals(api.fingerprint)) return;
        closeDrafts(false);
        drafts = TextDrafts.open(this, api.fingerprint, renderHandler::post, this::displayDraft, () -> {
            if (!isDestroyed()) ui.toast("无法读写本地草稿，请解锁手机并检查存储空间");
        });
    }

    private void flushDrafts() {
        renderHandler.removeCallbacks(saveDrafts);
        saveDrafts.run();
    }

    private void closeDrafts(boolean erase) {
        if (composer != null) composer.resetImeRun();
        renderHandler.removeCallbacks(saveDrafts);
        if (drafts != null) drafts.close(erase);
        drafts = null;
    }

    private void displayDraft() {
        if (composer == null || drafts == null || api == null || !drafts.computer.equals(api.fingerprint)) return;
        String text = drafts.get(selectedThreadId);
        if (TextUtils.equals(composer.getText(), text)) return;
        displayingDraft = true;
        try {
            composer.setText(text);
            composer.setSelection(composer.length());
        } finally {
            displayingDraft = false;
        }
    }

    private void selectDraft(String chat) {
        if (chat.equals(selectedThreadId)) return;
        if (composer != null) composer.resetImeRun();
        dismissContext();
        if (taskPanel != null) taskPanel.dismissDiff();
        if (transcriptSearch != null) transcriptSearch.close();
        cancelVoice();
        flushDrafts();
        selectedThreadId = chat;
        displayDraft();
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
                if (settingsDialogs != null) settingsDialogs.close();
                if (api != null && !api.fingerprint.equals(client.fingerprint)) {
                    if (attachments != null) attachments.cancelUploadsForComputer(api.fingerprint);
                    generation++;
                    api.cancel();
                    stopService(new Intent(MainActivity.this, SessionService.class));
                    cancelVoice();
                    clearReadingPositions();
                    approvalAndQuestionUi.clearAnswers();
                    sentMessages = new SentMessages();
                    expandedTools.clear();
                    summaryChoices.clear();
                    processChoices.clear();
                    revealed.clear();
                }
                Diagnostics.resetConnectionQuality();
                api = client;
                bindDrafts();
                selectedThreadId = getPreferences(MODE_PRIVATE).getString("selected:" + api.fingerprint, "");
                currentState = null;
                chatPage();
                if (visible) beginPolling();
            }
            @Override public void onConnectionSwitched(RemoteApi candidate, JSONObject verified, String mode) throws Exception {
                switchConnection(candidate, verified, mode, false);
            }
            @Override public SmartRoutePolicy.Link smartRouteLink() {
                if (api == null || !pendingVpnMode.isEmpty() || !commandChannels.isEmpty() || !modelChanges.isEmpty()
                        || !SessionService.archives.label(api.fingerprint).isEmpty()
                        || attachments != null && attachments.transferring() || chatFiles.transferring())
                    return SmartRoutePolicy.Link.BLOCKED;
                return SessionService.smartRouteLink(api);
            }
            @Override public void onSmartRouteSwitched(RemoteApi candidate, JSONObject verified, String mode) throws Exception {
                switchConnection(candidate, verified, mode, true);
            }
            private void switchConnection(RemoteApi candidate, JSONObject verified, String mode, boolean automatic) throws Exception {
                if (settingsDialogs != null) settingsDialogs.close();
                if (!automatic && attachments != null && api != null) attachments.cancelUploadsForComputer(api.fingerprint);
                if (automatic && api != null) api.retireReadChannel();
                Diagnostics.resetConnectionQuality();
                api = candidate;
                generation++;
                Intent intent = new Intent(MainActivity.this, SessionService.class)
                    .setAction("switch-address")
                    .putExtra("automatic", automatic)
                    .putExtra("networkMode", mode);
                if (!selectedThreadId.isEmpty()) intent.putExtra("threadId", selectedThreadId);
                startForegroundService(intent);
                if (!verified.has("computer")) verified = MobileState.copyFields(verified).put("computer", candidate.fingerprint);
                render(verified);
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
                changeModel(payload, confirmed, failed);
            }
        });

        promptManager = new PromptManagerDialog(this, ui, worker, () -> api);

        settingsDialogs = new SettingsDialogs(this, ui, new SettingsDialogs.Host() {
            @Override public RemoteApi api() { return api; }
            @Override public ConnectionController connection() { return connection; }
            @Override public AppUpdates appUpdates() { return appUpdates; }
            @Override public void onPollNow() { connection.reconnect(); }
            @Override public void onOpenGuide() { connectionPage(); }
            @Override public void onOpenNatPierce() { openNatPierce(); }
            @Override public void onOpenEasyTier() { connection.easyTierDialog(); }
            @Override public void onOpenVoiceModels() { openVoiceModels(false); }
            @Override public void onComposerSettingsChanged() {
                voiceReady = VoiceModels.ready(MainActivity.this) && getPreferences(MODE_PRIVATE).getBoolean("voiceEnabled", true);
                setButtons(currentThread != null && currentThread.optBoolean("ready"));
            }
            @Override public void onOpenPrompts() { promptManager.open(); }
            @Override public void onClearPreviewCache() {
                worker.execute(() -> {
                    int count = chatFiles.clearPreviewCache();
                    runOnUiThread(() -> {
                        if (!isDestroyed()) ui.toast("已清理 " + count + " 个缓存文件");
                    });
                });
            }
            @Override public void onExportDiagnostics() {
                ui.showChatDialog(new AlertDialog.Builder(MainActivity.this).setTitle("诊断日志")
                    .setItems(new String[]{"分享诊断日志","复制诊断摘要","保存到本地"},(dialog,index)->{
                if(index==0){Diagnostics.share(MainActivity.this,chatFiles);return;}
                if(index==1){
                    getSystemService(android.content.ClipboardManager.class).setPrimaryClip(
                        android.content.ClipData.newPlainText("Codex LAN",Diagnostics.summary(MainActivity.this)));
                    ui.toast("摘要已复制");return;
                }
                Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("text/plain")
                    .putExtra(Intent.EXTRA_TITLE, "codex-lan-diagnostics.txt");
                try {
                    startActivityForResult(intent, REQUEST_EXPORT_DIAGNOSTICS);
                } catch (android.content.ActivityNotFoundException unavailable) {
                    ui.toast("手机未提供文件保存界面");
                }
                }));
            }
            @Override public void onClearPairing() {
                connection.lockManualRoute();
                Diagnostics.resetConnectionQuality();
                generation++;
                if (api != null) {
                    if (attachments != null) attachments.cancelUploadsForComputer(api.fingerprint);
                    api.cancel();
                }
                stopService(new Intent(MainActivity.this, SessionService.class));
                SessionService.latest = null;
                cancelVoice();
                closeDrafts(true);
                api = null;
                currentState = null;
                selectedThreadId = "";
                clearReadingPositions();
                approvalAndQuestionUi.clearAnswers();
                sentMessages = new SentMessages();
                revealed.clear();
                synchronized (NetworkSettings.class) { storage.clear(); }
                connectionPage();
            }
        });

        approvalAndQuestionUi = new ApprovalAndQuestionUi(this, ui, new ApprovalAndQuestionUi.Host() {
            @Override public RemoteApi api() { return api; }
            @Override public int generation() { return generation; }
            @Override public String selectedThreadId() { return selectedThreadId; }
            @Override public boolean isSending() { return MainActivity.this.isSending(); }
            @Override public boolean canRespond(String chat, String field, JSONObject request) {
                if (api == null || !chat.equals(selectedThreadId)
                        || !MobileState.unavailableReason(currentState, currentThread, isSending()).isEmpty()
                        || !ConversationStatus.stillPending(currentThread, chat, field, request)) return false;
                JSONObject latest = SessionService.latest;
                if (latest == null) return false;
                if (!latest.optBoolean("online") || !ChatCatalog.contains(latest, api.fingerprint, chat)
                        || SessionService.archives.hides(api.fingerprint, chat)) return false;
                JSONArray threads = latest.optJSONArray("threads");
                for (int i = 0; threads != null && i < threads.length(); i++) {
                    if (ConversationStatus.stillPending(threads.optJSONObject(i), chat, field, request)) return true;
                }
                return false;
            }
            @Override public void sendCommand(JSONObject payload) { command(payload, false); }
            @Override public void onQuestionDismissed() {
                try { render(currentState); } catch (Exception ignored) {}
            }
        });
    }

    private void base(String title, String subtitle) {
        PreviewWebView.release(this);
        if (chatAdapter != null) {
            chatAdapter.richHints.clear();
            chatAdapter.clearRichCache();
        }
        root = ui.vertical();
        root.setBackgroundColor(ui.background);
        root.setPadding(ui.dp(20), ui.dp(14), ui.dp(20), ui.dp(10));
        root.setClipToPadding(false);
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
        split=new SplitHost(ui,root);
        setContentView(split);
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
        if (transcriptSearch != null) transcriptSearch.close();
        flushDrafts();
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
        if (taskPanel != null && taskPanel.dismissMenu()) return;
        if (transcriptSearch != null && transcriptSearch.close()) return;
        if (split != null && split.back()) return;
        if (connectionGuideVisible && api != null) {
            leaveConnectionGuide();
            return;
        }
        super.onBackPressed();
    }

    private void openNatPierce() {
        connection.lockManualRoute();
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
        dismissContext();
        if (transcriptSearch != null) transcriptSearch.close();
        saveReadingPosition();
        navigation = null;
        connectionGuideVisible = false;
        currentThread = null;
        rowHistory = null;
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
        selectChat.setOnLongClickListener(v -> {
            returnToPrevious();
            return true;
        });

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
        status.setPadding(0, 0, 0, 0);
        status.setMinHeight(ui.dp(25));
        status.setGravity(Gravity.CENTER_VERTICAL);
        status.setTextIsSelectable(false);
        status.setSingleLine(true);
        status.setEllipsize(TextUtils.TruncateAt.END);
        status.setContentDescription("切换连接方式");
        statusLine.addView(status, new LinearLayout.LayoutParams(0, -1, 1));
        heading.addView(statusLine, new LinearLayout.LayoutParams(-1, ui.dp(25)));
        connectionProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        connectionProgress.setIndeterminate(true);
        connectionProgress.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(ui.accent));
        connectionProgress.setContentDescription("聊天连接进度");
        LinearLayout.LayoutParams connectionProgressParams = new LinearLayout.LayoutParams(-1, ui.dp(2));
        connectionProgressParams.topMargin = ui.dp(2);
        heading.addView(connectionProgress, connectionProgressParams);
        connectionProgress.setVisibility(View.GONE);
        status.setOnClickListener(v -> connection.connectionModeDialog(v));
        statusLine.setOnClickListener(v -> connection.connectionModeDialog(status));

        header.addView(heading, new LinearLayout.LayoutParams(0, -2, 1));

        usageBadge = ui.text("余额 --", 12, ui.accent);
        usageBadge.setTextIsSelectable(false);
        usageBadge.setSingleLine(true);
        usageBadge.setGravity(Gravity.CENTER);
        usageBadge.setPadding(ui.dp(10), ui.dp(6), ui.dp(10), ui.dp(6));
        GradientDrawable badgeBg = ui.rounded(palette.dark ? Color.argb(38, 48, 209, 88) : Color.argb(24, 22, 128, 61), 16);
        badgeBg.setStroke(Math.max(1, ui.dp(1)), palette.dark ? Color.argb(90, 48, 209, 88) : Color.argb(70, 22, 128, 61));
        usageBadge.setBackground(ui.pressable(badgeBg, 16, false));
        usageBadge.setContentDescription("查看余额与 Token 消耗统计");
        usageBadge.setOnClickListener(v -> usageDialog());
        LinearLayout.LayoutParams badgeParams = new LinearLayout.LayoutParams(-2, ui.dp(34));
        badgeParams.gravity = Gravity.CENTER_VERTICAL;
        header.addView(usageBadge, badgeParams);
        Button find = ui.icon("search", "搜索当前聊天", false);
        header.addView(find, new LinearLayout.LayoutParams(ui.dp(46), ui.dp(46)));
        Button tasks = ui.icon("side", "任务管理", false);
        header.addView(tasks, new LinearLayout.LayoutParams(ui.dp(46), ui.dp(46)));
        updateUsageIndicator();
        root.addView(header);

        renderRevision++;
        deferredRows = null;
        displayedChat = "";
        listScrolling = false;

        scroll = new TranscriptListView(this);
        scroll.onReadingGesture = this::cancelNavigation;
        scroll.setItemsCanFocus(true);
        scroll.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);
        scroll.onViewportSettled = this::updateLatestJump;
        scroll.onScrollSettled = () -> {
            listScrolling = false;
            if (deferredRows != null) {
                renderHandler.removeCallbacks(flushRows);
                applyDeferredRowsIfCurrent();
            }
        };
        scroll.setDivider(null);
        scroll.setDividerHeight(0);
        scroll.setCacheColorHint(Color.TRANSPARENT);
        scroll.setSelector(android.R.color.transparent);
        scroll.setClipToPadding(false);
        scroll.setPadding(0, ui.dp(20), 0, ui.dp(16));
        scroll.setVerticalScrollBarEnabled(false);
        chatAdapter = new ChatAdapter();
        scroll.setAdapter(chatAdapter);
        transcriptSearch = new TranscriptSearchBar(ui, header, worker, () -> chatAdapter.rows,
            scroll::getFirstVisiblePosition, this::jumpToMatch, () -> loadOlder(true));
        root.addView(transcriptSearch);
        find.setOnClickListener(v -> {
            if (displayedChat.isEmpty() || !displayedChat.equals(selectedThreadId) || currentThread == null) {
                ui.toast("请等待聊天加载");
                return;
            }
            messageActions.dismiss();
            transcriptSearch.open();
            updateSearchPaging();
        });

        LinearLayout historyArea = new LinearLayout(this);
        FrameLayout transcript = new FrameLayout(this);
        transcript.addView(scroll, new FrameLayout.LayoutParams(-1, -1));
        historyNotice=ui.text("",12,ui.foreground);
        historyNotice.setTextIsSelectable(false);
        historyNotice.setGravity(Gravity.CENTER);
        historyNotice.setPadding(ui.dp(14),0,ui.dp(14),0);
        historyNotice.setBackground(ui.pressable(ui.cardSurface(49,49,49,16),16,false));
        historyNotice.setOnClickListener(v->loadOlder(true));
        historyNotice.setVisibility(View.GONE);
        transcript.addView(historyNotice,new FrameLayout.LayoutParams(-2,ui.dp(36),Gravity.TOP|Gravity.CENTER_HORIZONTAL));

        latestJump = ui.text("↓ 回到最新", 12, ui.foreground);
        latestJump.setTextIsSelectable(false);
        latestJump.setGravity(Gravity.CENTER);
        latestJump.setPadding(ui.dp(14), 0, ui.dp(14), 0);
        latestJump.setBackground(ui.pressable(ui.cardSurface(49, 49, 49, 22), 22, false));
        latestJump.setElevation(ui.dp(4));
        latestJump.setOnClickListener(v -> {
            cancelNavigation();
            if (chatAdapter.getCount() > 0) scroll.showLatest();
        });
        FrameLayout.LayoutParams jumpParams = new FrameLayout.LayoutParams(-2, ui.dp(40), Gravity.BOTTOM | Gravity.RIGHT);
        jumpParams.setMargins(0, 0, ui.dp(12), ui.dp(14));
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
                if(first>3)historyNotice.setVisibility(View.GONE);
                else if(total>0&&count>0&&listScrolling&&displayedChat.equals(selectedThreadId))loadOlder(false);
            }
            @Override public void onScrollStateChanged(AbsListView v, int state) {
                scroll.scrollStateChanged(state);
                listScrolling = state != SCROLL_STATE_IDLE;
                if(listScrolling&&v.getFirstVisiblePosition()<=3&&v.getCount()>0)loadOlder(false);
                if (listScrolling) {
                    cancelNavigation();
                    messageActions.dismiss();
                }
                if (!listScrolling && deferredRows != null) {
                    renderHandler.removeCallbacks(flushRows);
                    applyDeferredRowsIfCurrent();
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
        dock.setPadding(ui.dp(10), ui.dp(4), ui.dp(10), ui.dp(5));
        dock.setBackground(ui.cardSurface(38,38,38,16));
        voiceReady = VoiceModels.ready(this) && getPreferences(MODE_PRIVATE).getBoolean("voiceEnabled", true);

        queueChip = ui.text("", 12, ui.accent);
        queueChip.setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(6));
        queueChip.setBackground(ui.pressable(ui.rounded(Color.TRANSPARENT, 12), 12, false));
        queueChip.setTextIsSelectable(false);
        queueChip.setVisibility(View.GONE);
        queueChip.setOnClickListener(v -> queueDialog());
        dock.addView(queueChip);

        composer = ui.configureField(new ComposerEditText(this,
            (uris, onEachDone) -> attachments != null && attachments.addUris(uris, onEachDone),
            this::attachPastedText), "发送消息");
        if (taskPanel != null) taskPanel.close();
        LinearLayout floating=ui.vertical();
        root.addView(floating);
        taskPanel = new TaskPanel(ui, split, floating, composer, tasks,
            (payload, done) -> command(payload, false, null, null, done), () -> confirmCompact(compactTarget()));
        composer.setBackgroundColor(Color.TRANSPARENT);
        composer.setSingleLine(false);
        boolean landscape=getResources().getConfiguration().orientation==android.content.res.Configuration.ORIENTATION_LANDSCAPE;
        composer.setMaxLines(landscape?2:6);
        composer.setMinLines(1);
        composer.setPadding(ui.dp(12), ui.dp(9), ui.dp(8), ui.dp(5));
        composer.setSaveEnabled(false);
        displayDraft();

        HorizontalScrollView attachmentScroll = new HorizontalScrollView(this);
        attachmentScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout attachmentStrip = new LinearLayout(this);
        attachmentStrip.setPadding(ui.dp(4), ui.dp(6), ui.dp(4), ui.dp(4));
        attachmentScroll.addView(attachmentStrip);
        dock.addView(attachmentScroll);
        attachmentScroll.setVisibility(View.GONE);

        composer.setGravity(Gravity.TOP|Gravity.START);
        dock.addView(composer,new LinearLayout.LayoutParams(-1,-2));
        LinearLayout controls = new LinearLayout(this);
        controls.setGravity(Gravity.CENTER_VERTICAL);
        addAttachment = ui.icon("plus", "添加图片或文件", false);
        controls.addView(addAttachment, new LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)));
        addAttachment.setOnClickListener(this::chooseAttachment);
        access=ui.text("",12,palette.dark?0xffffb499:0xff98533b);
        access.setTextIsSelectable(false);
        access.setVisibility(View.GONE);
        controls.addView(access);
        access.setMinHeight(ui.dp(44));
        access.setGravity(Gravity.CENTER_VERTICAL);
        access.setOnClickListener(v->chooseAccess());
        modelChoice = ui.powerText("选择模型  ⌄", 12, ui.muted);
        modelChoice.setTextIsSelectable(false);
        modelChoice.setSingleLine(true);
        modelChoice.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        modelChoice.setMinHeight(ui.dp(48));
        modelChoice.setEllipsize(TextUtils.TruncateAt.END);
        modelChoice.setPadding(ui.dp(6), ui.dp(3), ui.dp(6), ui.dp(3));
        modelChoice.setBackground(ui.pressable(ui.rounded(Color.TRANSPARENT, 12), 12, false));
        modelChoice.setContentDescription("选择模型与思考强度");
        modelChoice.setOnClickListener(v -> modelPicker.openDialog());
        FrameLayout modelSlot = new FrameLayout(this);
        modelSlot.addView(modelChoice, new FrameLayout.LayoutParams(-2,-2,Gravity.END | Gravity.CENTER_VERTICAL));
        LinearLayout.LayoutParams modelSlotParams = new LinearLayout.LayoutParams(0,-2,1);
        modelSlotParams.rightMargin = ui.dp(6);
        controls.addView(modelSlot, modelSlotParams);

        send = ui.icon("send", "发送消息", true);
        controls.addView(send, new LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)));
        dock.addView(controls);
        taskPanel.attachComposer(controls);
        usageStrip=ui.text("",11,ui.muted);
        usageStrip.setGravity(Gravity.CENTER);
        usageStrip.setTextIsSelectable(false);
        usageStrip.setPadding(0,0,0,0);
        usageStrip.setSingleLine(true);
        usageStrip.setEllipsize(TextUtils.TruncateAt.END);
        if (Build.VERSION.SDK_INT >= 26) usageStrip.setAutoSizeTextTypeUniformWithConfiguration(
            9,11,1,android.util.TypedValue.COMPLEX_UNIT_SP);
        usageStrip.setVisibility(View.INVISIBLE);
        usageStrip.setOnClickListener(v -> showContext());
        dock.addView(usageStrip,new LinearLayout.LayoutParams(-1,ui.dp(20)));
        LinearLayout.LayoutParams dockParams = new LinearLayout.LayoutParams(-1, -2);
        dockParams.topMargin = ui.dp(8);
        root.addView(dock, dockParams);
        sendStatus = new ComposerStatusView(ui);
        root.addView(sendStatus, new LinearLayout.LayoutParams(-1, ui.dp(26)));
        taskPanel.onPromptVisibilityChanged(ask -> {
            planPromptActive = ask;
            dockParams.topMargin = ui.dp(ask ? 2 : 8);
            dock.setLayoutParams(dockParams);
            dock.setBackground(ask ? null : ui.cardSurface(38, 38, 38, 16));
            dock.setPadding(ui.dp(ask ? 6 : 10), ui.dp(ask ? 2 : 4), ui.dp(ask ? 6 : 10), ui.dp(ask ? 0 : 5));
            composer.setVisibility(ask ? View.GONE : View.VISIBLE);
            attachmentScroll.setVisibility(ask ? View.GONE : (attachments != null && attachments.hasFiles() ? View.VISIBLE : View.GONE));
            addAttachment.setVisibility(ask ? View.GONE : View.VISIBLE);
            send.setVisibility(ask ? View.GONE : View.VISIBLE);
            if (ask) {
                queueChip.setVisibility(View.GONE);
                access.setVisibility(View.GONE);
                usageStrip.setVisibility(View.GONE);
            }
            FrameLayout.LayoutParams mp = (FrameLayout.LayoutParams) modelChoice.getLayoutParams();
            mp.gravity = (ask ? Gravity.START : Gravity.END) | Gravity.CENTER_VERTICAL;
            modelChoice.setLayoutParams(mp);
            modelChoice.setGravity((ask ? Gravity.START : Gravity.END) | Gravity.CENTER_VERTICAL);
            if (!ask) {
                if (attachments != null) attachments.sync();
                setButtons(currentThread != null && currentThread.optBoolean("ready"));
                updateUsageStrip();
            }
        });

        send.setOnLongClickListener(v -> {
            if (speechInput != null && speechInput.running()) speechInput.stop();
            else if (voiceReady && !MobileState.hasDraftText(composer.getText())) beginVoiceInput();
            else ui.toast("点击发送消息");
            return true;
        });

        sendStatus.setOnClickListener(view -> {
            if (sendStatus.showDetails()) return;
            if (isSending()) return;
            if (bridgeUnavailable(currentThread) && currentState != null && currentState.optBoolean("online")) {
                ui.toast("请在电脑的 Codex++ 中热重载拓展，手机会自动重试");
                beginPolling(true);
            } else {
                connection.reconnect();
            }
        });

        send.setOnClickListener(view -> {
            if (speechInput != null && speechInput.running()) {
                if (!MobileState.hasDraftText(composer.getText())) {
                    speechInput.stop();
                    return;
                }
                cancelVoice();
            }
            boolean hasFiles = attachments != null && attachments.hasFiles();
            if (taskPanel.submitGoal(hasFiles)) return;
            String action = composerAction(hasFiles || MobileState.hasDraftText(composer.getText()));
            if ("queue-resume".equals(action) || "goal-resume".equals(action) || "continue".equals(action)) {
                try {
                    if ("queue-resume".equals(action)) {
                        JSONObject first = currentThread.getJSONArray("queuedMessages").getJSONObject(0);
                        JSONObject request = queueRequest(new QueueTarget(api, selectedThreadId, first), action);
                        if (request != null) command(request, false);
                    } else if ("goal-resume".equals(action)) {
                        command(new JSONObject().put("op","goal-set").put("status","active").put("version",currentThread.getJSONObject("tasks").getString("goalVersion")), false);
                    } else {
                        JSONArray turns=currentThread.getJSONArray("turns");
                        command(new JSONObject().put("op",action).put("turnId",turns.getJSONObject(turns.length()-1).getString("id")),false);
                    }
                } catch (Exception e) { ui.toast(ui.error(e)); }
            } else if ("interrupt".equals(action)) {
                try {
                    command(new JSONObject().put("op", "interrupt").put("turnId", MobileState.activeTurnId(currentThread)), false);
                } catch (Exception e) {
                    ui.toast(ui.error(e));
                }
            } else if (!"none".equals(action)) {
                submit(action);
            } else if (voiceReady && !isSending() && !MobileState.hasDraftText(composer.getText())) {
                ui.toast("长按按钮，语音输入");
            }
        });

        EditText input = composer;
        composer.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int c, int f) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (composer != input) return;
                // Editing the current chat takes precedence over a late create receipt.
                if (!displayingDraft && creationChoice == chatChoice) chatChoice++;
                if (!displayingDraft && drafts != null && api != null && drafts.computer.equals(api.fingerprint)) {
                    drafts.put(selectedThreadId, s);
                    renderHandler.removeCallbacks(saveDrafts);
                    renderHandler.postDelayed(saveDrafts, 350);
                }
                taskPanel.filter(s);
                if (!voiceUpdating && speechInput != null && speechInput.running()) cancelVoice();
                setButtons(currentThread != null && currentThread.optBoolean("ready"));
            }
            @Override public void afterTextChanged(Editable e) {}
        });

        attachments.bind(attachmentStrip);
        setButtons(false);
    }

    private boolean chatComposerActive() {
        return visible && !connectionGuideVisible && !planPromptActive && taskPanel != null && !taskPanel.composingGoal()
            && api != null && attachments != null && !isSending() && currentState != null
            && api.fingerprint.equals(currentState.optString("computer"))
            && !SessionService.archives.hides(api.fingerprint, selectedThreadId);
    }

    private boolean attachPastedText(String text) {
        if (!chatComposerActive()) return false;
        if (attachments.addPastedText(text, currentThread, SessionService.latest, null)) return true;
        ui.toast("当前会话未同步或不可写，长文本保留在输入框");
        return false;
    }

    private void chooseAttachment(View anchor) {
        EditText input = composer;
        RemoteApi computer = api;
        String chat = selectedThreadId;
        PastedText.Selection selection = chatComposerActive() && input.length() >= PastedText.MIN_CODE_POINTS
            ? PastedText.Selection.capture(input.getText().toString(), input.getSelectionStart(), input.getSelectionEnd())
            : null;
        attachments.choose(anchor, selection, () -> {
            if (selection == null) return;
            java.util.function.BooleanSupplier unchanged = () -> input == composer && computer == api
                && chat.equals(selectedThreadId) && chatComposerActive() && TextUtils.equals(input.getText(), selection.draft());
            if (!unchanged.getAsBoolean() || !attachments.addPastedText(selection.text(), currentThread, SessionService.latest, () -> {
                if (unchanged.getAsBoolean()) input.getText().delete(selection.start(), selection.end());
            })) {
                ui.toast("会话或草稿已变化，未转换文字");
            }
        });
    }

    private void restoreSavedNetwork() {
        if (api == null || !pendingVpnMode.isEmpty() || networkRestoreAttempted || PairingCoordinator.busy()
                || SessionService.automaticRecoveryBlocked()) return;
        String mode = NetworkSettings.preferences(this).getString("networkMode", "lan");
        if (!NetworkSettings.canRestore(this, mode)) return;
        boolean nat = "natpierce".equals(mode);
        if (nat ? NatPierceVpnService.running : EasyTierVpnService.running) return;
        if (!NetworkSettings.availableForVpn(this, true, false)) return;
        try {
            JSONObject saved = new SecureSession(this, mode).load();
            if (saved == null || (nat && NatPierceProfile.restoreTarget(saved, storage.load()).optString("target").isEmpty())) return;
            networkRestoreAttempted = true;
            Intent permission = VpnService.prepare(this);
            if (permission != null) {
                if (NetworkSettings.smartRouteEnabled(this)) return;
                pendingVpnMode = mode;
                startActivityForResult(permission, 206);
            } else if (!(nat ? NatPierceVpnService.releasing() : EasyTierVpnService.releasing())) {
                startSavedVpnRestore(mode);
            }
        } catch (Exception ignored) {
            pendingVpnMode = "";
            ui.toast("自动连接失败，请检查" + (nat ? "皎月连" : "EasyTier") + "设置");
        }
    }

    private void startSavedVpnRestore(String mode) {
        Intent service = new Intent(this, "natpierce".equals(mode) ? NatPierceVpnService.class : EasyTierVpnService.class)
            .setAction("restore");
        startForegroundService(service);
    }

    private void resetHistory(String key){
        if(olderChannel!=null)olderChannel.cancel();
        olderChannel=null;
        rowHistory = null;
        historyKey=key;
        historyEnd=historyFailed=historyRebased=false;
        historyPages=0;
        olderCursor="";
        olderPage=null;
        if(historyNotice!=null)historyNotice.setVisibility(View.GONE);
    }
    private void updateSearchPaging() {
        if (transcriptSearch == null || transcriptSearch.getVisibility() != View.VISIBLE) return;
        boolean more = !historyEnd && currentThread != null && currentThread.optBoolean("historyPartial")
            && currentThread.optBoolean("ready") && !currentThread.optBoolean("metadataOnly")
            && currentState != null && currentState.optBoolean("online");
        transcriptSearch.paging(more, olderChannel != null, historyFailed);
    }

    private void loadOlder(boolean retry){
        if(historyEnd||currentThread==null||api==null||currentState==null||!currentState.optBoolean("online")
            ||!selectedThreadId.equals(currentThread.optString("id"))||currentThread.optBoolean("metadataOnly")
            ||!currentThread.optBoolean("ready")||isDestroyed())return;
        if(scroll.getFirstVisiblePosition()<=3){
            historyNotice.setVisibility(View.VISIBLE);
            historyNotice.setText(historyFailed&&!retry?"历史加载失败，点击重试":"正在加载更早的消息…");
        }
        if(olderChannel!=null||historyFailed&&!retry)return;
        if(retry)historyRebased=false;
        historyFailed=false;
        String chat=selectedThreadId,cursor=olderCursor;
        JSONObject previous=olderPage;
        RemoteApi channel=olderChannel=api.readChannel();
        updateSearchPaging();
        historyWorker.execute(()->{
            try{
                String path="/v1/history?paged=1&limit=15&threadId="+Uri.encode(chat)
                    +(cursor.isEmpty()?"":"&cursor="+Uri.encode(cursor));
                JSONObject page=channel.call("GET",path,null,null).getJSONObject("thread");
                if(!chat.equals(page.getString("id")))throw new IllegalStateException();
                String next=page.isNull("nextCursor")?"":page.getString("nextCursor");
                if(!next.isEmpty()&&next.equals(cursor))throw new IllegalStateException();
                JSONObject merged=previous==null?page:MobileState.prependHistory(previous,page);
                runOnUiThread(()->{
                    if(channel!=olderChannel)return;
                    olderChannel=null;
                    historyNotice.setVisibility(View.GONE);
                    try{
                        // A new turn may have arrived while loading an older cursor.
                        JSONObject base=previous==olderPage?merged:MobileState.prependHistory(olderPage,page);
                        olderPage=MobileState.advancePage(base,currentThread);
                    }catch(Exception invalid){
                        Diagnostics.recordEvent("history.page.invalid");
                        olderPage=null;
                    }
                    if(olderPage==null){
                        olderCursor="";
                        historyPages=0;
                        if(!historyRebased){
                            historyRebased=true;
                            loadOlder(false);
                        }else{
                            historyFailed=true;
                            updateSearchPaging();
                            historyNotice.setText("历史记录已变化，点击重新加载");
                            if(scroll.getFirstVisiblePosition()<=3)historyNotice.setVisibility(View.VISIBLE);
                        }
                        return;
                    }
                    historyRebased=false;
                    olderCursor=next;
                    historyPages++;
                    historyEnd=next.isEmpty();
                    updateSearchPaging();
                    renderRevision++;
                    scheduleRows();
                });
            }catch(Exception failure){
                Diagnostics.recordEvent("history.page.failed "+failure.getClass().getSimpleName());
                runOnUiThread(()->{
                    if(channel!=olderChannel)return;
                    olderChannel=null;
                    historyFailed=true;
                    updateSearchPaging();
                    historyNotice.setText("历史加载失败，点击重试");
                    if(scroll.getFirstVisiblePosition()<=3)historyNotice.setVisibility(View.VISIBLE);
                });
            }finally{channel.cancel();}
        });
    }
    private void scheduleRows() {
        if (!isDestroyed() && currentThread != null && !renderHandler.hasCallbacks(prepareRows)) {
            renderHandler.post(prepareRows);
        }
    }

    private void refreshLocalMessage(String chat) {
        if (!chat.equals(selectedThreadId)) return;
        renderRevision++;
        // Promote any delayed metadata refresh to the next UI turn.
        renderHandler.removeCallbacks(prepareRows);
        scheduleRows();
    }

    private int firstRowTop() {
        View first = scroll.getChildAt(0);
        return first == null ? 0 : first.getTop();
    }

    private void deferRows(PreparedRows rows) {
        deferredRows = rows;
        deferredSelectionGeneration = renderGate.selectionGeneration();
        if (!renderHandler.hasCallbacks(flushRows)) {
            deferredFirst = scroll.getFirstVisiblePosition();
            deferredTop = firstRowTop();
            renderHandler.postDelayed(flushRows, 250);
        }
    }

    private void applyDeferredRowsIfCurrent() {
        PreparedRows rows = deferredRows;
        int expectedSelectionGeneration = deferredSelectionGeneration;
        deferredRows = null;
        if (!renderGate.isCurrent(expectedSelectionGeneration, visible)) return;
        applyRows(rows);
    }

    private void flushRowsWhenStill() {
        if (isDestroyed() || deferredRows == null) return;
        if (!renderGate.isCurrent(deferredSelectionGeneration, visible)) {
            deferredRows = null;
            return;
        }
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
        PreparedRows rows = deferredRows;
        deferredRows = null;
        applyRows(rows);
    }

    private String sendMode() {
        return getPreferences(MODE_PRIVATE).getString("chatSendMode", "steer");
    }

    private String composerAction(boolean hasContent) {
        return MobileState.composerAction(currentState, currentThread, isSending(), hasContent, sendMode());
    }

    private void submit(String operation) {
        String blocked = MobileState.unavailableReason(currentState, currentThread, isSending());
        if (!blocked.isEmpty()) {
            ui.toast(blocked);
            return;
        }
        String chat = selectedThreadId;
        if (api == null || !chat.equals(currentThread.opt("id"))) {
            ui.toast("请等待当前聊天加载完成");
            return;
        }
        Editable input = composer.getText();
        boolean hasText = MobileState.hasDraftText(input);
        if (!hasText && !attachments.hasFiles()) {
            ui.toast("请先输入消息或选择附件");
            return;
        }
        if (!attachments.ready()) {
            ui.toast("请等待附件上传完成，上传失败的附件可点击重试");
            return;
        }
        try {
            JSONObject payload = new JSONObject().put("op", operation);
            if (taskPanel != null && !taskPanel.prepare(payload)) return;
            String computer = api.fingerprint;
            String draft = drafts != null && computer.equals(drafts.computer)
                ? drafts.snapshotForSend(chat, input) : input.toString();
            payload.put("text", hasText ? draft : "请查看附件。");
            JSONArray uploaded = attachments.ids();
            if (uploaded.length() > 0) payload.put("attachments", uploaded);
            command(payload, true, () -> {
                if (drafts != null && computer.equals(drafts.computer) && drafts.confirmed(chat, draft)
                        && chat.equals(selectedThreadId) && TextUtils.equals(composer.getText(), draft)) {
                    displayDraft();
                }
                attachments.sent(computer, chat, uploaded);
            });
        } catch (Exception e) {
            ui.toast(ui.error(e));
        }
    }

    private void command(JSONObject payload, boolean fromComposer) {
        command(payload, fromComposer, null, null);
    }

    private void command(JSONObject payload, boolean fromComposer, Runnable confirmed) {
        command(payload, fromComposer, confirmed, null);
    }

    private final class ModelChange {
        final String id = UUID.randomUUID().toString();
        final String chat = selectedThreadId;
        final RemoteApi owner = api;
        final RemoteApi channel = owner.readChannel();
        final int epoch = generation;
        final JSONObject request;
        final Runnable confirmed, failed;
        final boolean alreadySelected;
        boolean acknowledged;

        ModelChange(JSONObject request, Runnable confirmed, Runnable failed) {
            this.request = request;
            this.alreadySelected = ModelPresentation.appliedToThread(request, currentThread);
            this.confirmed = confirmed;
            this.failed = failed;
        }

        void submit() {
            try {
                channel.changeModel(request, id, alreadySelected, () -> runOnUiThread(() -> {
                    if (modelChanges.get(chat) != this || owner != api || epoch != generation) return;
                    acknowledged = true;
                    if (chat.equals(selectedThreadId)) setButtons(false);
                }));
                runOnUiThread(() -> finish(null));
            } catch (Exception error) {
                runOnUiThread(() -> finish(error));
            }
        }

        void finish(Exception error) {
            if (modelChanges.get(chat) != this) return;
            modelChanges.remove(chat);
            commands.finish(chat, id);
            channel.retireReadChannel();
            if (epoch != generation || owner != api) return;
            if (error == null) {
                if (chat.equals(selectedThreadId) && currentThread != null && chat.equals(currentThread.optString("id"))) {
                    try {
                        String tier = request.optString("serviceTier", currentThread.optString("serviceTier"));
                        currentThread = MobileState.copyFields(currentThread).put("model", request.getString("model"))
                            .put("reasoningEffort", request.getString("effort")).put("serviceTier", tier);
                        ((PowerLabel) modelChoice).showModel(request.optString("model"), request.optString("effort"), "priority".equals(tier));
                    } catch (Exception ignored) {}
                }
                modelPicker.onModelUpdated(owner, chat, request);
                if (confirmed != null) confirmed.run();
            } else {
                if (failed != null) failed.run();
                if (error instanceof RemoteApi.NotSent) ui.toast("模型请求未发出，请检查连接");
                else ui.toast((error instanceof RemoteApi.ApiException ? "电脑拒绝切换模型：" : "模型设置待核对：") + ui.error(error));
            }
            setButtons(currentThread != null && currentThread.optBoolean("ready"));
        }
    }

    private void changeModel(JSONObject payload, Runnable confirmed, Runnable failed) {
        if (currentThread == null || api == null || isSending() || !selectedThreadId.equals(currentThread.optString("id"))) {
            if (failed != null) failed.run();
            return;
        }
        try {
            payload.put("threadId", selectedThreadId);
        } catch (Exception invalid) {
            if (failed != null) failed.run();
            return;
        }
        ModelChange change = new ModelChange(payload, confirmed, failed);
        if (!commands.begin(change.chat, change.id)) return;
        if (creationChoice == chatChoice) chatChoice++;
        modelChanges.put(change.chat, change);
        setButtons(false);
        submissions.execute(change::submit);
    }

    private void command(JSONObject payload, boolean fromComposer, Runnable confirmed, Runnable failed) {
        command(payload, fromComposer, confirmed, failed, null);
    }

    private void command(JSONObject payload, boolean fromComposer, Runnable confirmed, Runnable failed, java.util.function.Consumer<JSONObject> result) {
        if (currentThread == null || api == null || isSending()) {
            if (result != null) ui.toast("请等待当前操作结束");
            return;
        }
        try {
            if (!payload.has("threadId")) payload.put("threadId", currentThread.getString("id"));
        } catch (Exception e) {
            return;
        }
        RemoteApi client = api;
        int epoch = generation;
        String id = UUID.randomUUID().toString();
        String chat = payload.optString("threadId");
        boolean localMessage = fromComposer
            && ("start".equals(payload.optString("op")) || "steer".equals(payload.optString("op")));
        SentMessages messages = sentMessages;
        final Set<String> before;
        final JSONArray sentFiles;
        try {
            sentFiles = localMessage ? attachments.sentFiles(payload.optJSONArray("attachments")) : null;
            before = localMessage ? SentMessages.users(currentThread).keySet() : null;
        } catch (Exception e) {
            return;
        }
        if (!commands.begin(chat, id)) return;
        if (creationChoice == chatChoice) chatChoice++;
        if (localMessage) {
            messages.pending(chat, id, payload.optString("text"), before, sentFiles);
            refreshLocalMessage(chat);
        }
        setButtons(false);
        RemoteApi channel = client.readChannel();
        commandChannels.put(id, channel);
        InteractionPriority.signal(payload.optString("op"));
        submissions.execute(() -> {
            try {
                JSONObject response;
                try {
                    response = channel.call("POST", "/v1/command", payload, id);
                } catch (RemoteApi.NotSent unavailable) {
                    // Only retry a message when the connection failed before sending the request.
                    if (!fromComposer || epoch != generation) throw unavailable;
                    Thread.sleep(ReconnectPolicy.lanDelay(1));
                    if (epoch != generation) throw unavailable;
                    response = channel.call("POST", "/v1/command", payload, id);
                }
                JSONObject outcome = response;
                if (localMessage) messages.confirmed(chat, id);
                runOnUiThread(() -> {
                    if (epoch == generation && client == api) {
                        if (result != null && chat.equals(selectedThreadId)) {
                            if ("fork".equals(payload.optString("op"))) selectBranch(chat, outcome);
                            result.accept(outcome);
                        }
                        if (localMessage) refreshLocalMessage(chat);
                        if (confirmed != null) confirmed.run();
                        if (outcome.optBoolean("queueRefreshPending")) {
                            ui.toast("电脑已确认操作，排队列表尚未同步，请勿重复提交");
                        }
                    }
                });
            } catch (Exception e) {
                Diagnostics.recordEvent("command " + payload.optString("op") + " failed " + e.getClass().getSimpleName());
                boolean unconfirmed = ConnectionFailure.commandUnconfirmed(e);
                if (localMessage) {
                    if (unconfirmed) messages.unconfirmed(chat, id);
                    else messages.failed(chat, id);
                }
                runOnUiThread(() -> {
                    if (epoch == generation && client == api) {
                        if (failed != null) failed.run();
                        if (localMessage) refreshLocalMessage(chat);
                        if (unconfirmed) {
                            if (visible && chat.equals(selectedThreadId)) beginPolling(true);
                            ui.toast(fromComposer ? "暂未收到电脑确认，草稿已保留。请先查看聊天，避免重复发送。"
                                : "暂未收到电脑确认，请先查看聊天状态。");
                        } else ui.toast(e instanceof RemoteApi.ApiException ? ui.error(e) : ConnectionFailure.describe(e));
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

    private void selectBranch(String source, JSONObject response) {
        String id = response.optString("id");
        if (id.isEmpty() || source.equals(id)) { ui.toast("电脑未返回分支"); return; }
        chatChoice++;
        selectDraft(id);
        openingChat = id;
        String name = response.optString("name", "聊天分支");
        try {
            startForegroundService(new Intent(this, SessionService.class).setAction(SessionService.ACTION_THREAD_CREATED)
                .putExtra("createdThreadId", id).putExtra("name", name).putExtra("baseThreadId", source));
            render(MobileState.addCreatedThread(currentState, id, name, source));
        } catch (Exception error) { beginPolling(true); }
    }

    private void setButtons(boolean ready) {
        if (send == null) return;
        messageActions.sync();
        if (attachments != null) attachments.sync();
        chatFiles.resumeDownloads(api);
        boolean active = !MobileState.activeTurnId(currentThread).isEmpty();
        String reason = MobileState.unavailableReason(currentState, currentThread, isSending());
        ready = ready && reason.isEmpty();
        boolean hasFiles = attachments != null && attachments.hasFiles();
        boolean empty = !hasFiles && !MobileState.hasDraftText(composer.getText());
        String action = composerAction(!empty);

        boolean dictating = speechInput != null && speechInput.running();
        boolean stop = "interrupt".equals(action) && !dictating;
        boolean resume = !dictating && (action.endsWith("-resume") || "continue".equals(action));
        boolean voice = empty && !stop && !resume && !isSending() && (voiceReady || dictating);

        send.setEnabled((ready && !"none".equals(action) || voice) && (!hasFiles || attachments.ready()));
        send.setAlpha(send.isEnabled() ? 1f : .35f);
        if (addAttachment != null) {
            addAttachment.setEnabled(api != null && !selectedThreadId.isEmpty() && !isSending());
            addAttachment.setAlpha(addAttachment.isEnabled() ? 1f : .4f);
        }

        String iconName = stop ? "stop" : resume ? "play" : voice ? "voice" : "send";
        String visualKey = iconName + ":" + empty + ":" + palette.dark;
        if (!visualKey.equals(lastSendVisualKey)) {
            lastSendVisualKey = visualKey;
            send.setStateListAnimator(null);
            int fill = voice || stop || resume || !empty ? 0xff1e1f21 : ui.muted;
            send.setBackground(new android.graphics.drawable.InsetDrawable(ui.pressable(ui.rounded(fill,18),18,true),ui.dp(4)));
            send.setPadding(ui.dp(12),0,ui.dp(12),0);
            send.setGravity(Gravity.CENTER);
            UiIcon image = new UiIcon(iconName, Color.WHITE);
            image.setBounds(0, 0, ui.dp(20), ui.dp(20));
            send.setCompoundDrawables(image, null, null, null);
        }

        UiKit.setDescription(send,
            dictating && empty ? "正在语音输入，点击结束"
                : isSending() ? "正在提交"
                : stop ? (voiceReady ? "停止当前回复，长按语音输入" : "停止当前回复")
                : resume ? ("queue-resume".equals(action) ? "继续队列" : "goal-resume".equals(action) ? "恢复目标" : "发送继续")
                : voice ? "语音输入，长按开始"
                : "queue".equals(action) ? "排队发送"
                : "steer".equals(action) ? "插话发送"
                : "发送消息"
        );

        JSONArray queued = currentThread == null ? null : currentThread.optJSONArray("queuedMessages");
        if (queueChip != null) {
            int count = queued == null ? 0 : queued.length();
            boolean visible = !planPromptActive && count > 0;
            queueChip.setVisibility(visible ? View.VISIBLE : View.GONE);
            if (visible) {
                boolean canResume = reason.isEmpty() && MobileState.canResumeQueue(currentThread, queued.optJSONObject(0));
                UiKit.setPlainText(queueChip, (canResume ? "队列待继续 " : "已排队 ")
                    + count + " 条 · " + (canResume ? "点击继续或查看" : "点击查看"));
            }
        }

        if (sendStatus != null) {
            if (currentState == null || !currentState.optBoolean("online")) {
                sendStatus.setStatusText(SessionService.phase == SessionService.ConnectionPhase.CONNECTING ? "" : "点此重连");
            } else if (creationChoice == chatChoice) {
                sendStatus.setStatusText(creationAcknowledged ? "电脑已收到，正在创建会话…" : "正在创建新会话…");
            } else if (modelChanges.containsKey(selectedThreadId)) {
                sendStatus.setStatusText(modelChanges.get(selectedThreadId).acknowledged
                    ? "电脑已收到，正在核对模型设置…" : "正在更新模型设置…");
            } else if (isSending()) {
                sendStatus.setStatusText("正在等待电脑确认…");
            } else if (bridgeUnavailable(currentThread)) {
                sendStatus.setStatusText("拓展离线 · 重试");
            } else if (!openingChat.isEmpty() && openingChat.equals(selectedThreadId)) {
                sendStatus.setStatusText("正在同步新会话…");
            } else if (currentThread != null && currentThread.optBoolean("ready") && (active || currentThread.optJSONObject("requestStatus") != null)) {
                sendStatus.showGeneration(currentThread);
            } else {
                sendStatus.setStatusText(
                    dictating && !voiceStatus.isEmpty() ? voiceStatus
                        : reason.isEmpty()
                        ? ("queue".equals(action) ? "消息将加入现有队列，按顺序发送" : "")
                        : reason + " · 点此重新同步"
                );
            }
        }
    }

    record QueueTarget(RemoteApi computer, String chat, String messageId, String text) {
        QueueTarget(RemoteApi computer, String chat, JSONObject message) {
            this(computer, chat, message.optString("id"), message.optString("text"));
        }

        boolean matches(RemoteApi current, String selected, JSONObject thread, String operation) {
            return computer != null && computer == current && !chat.isEmpty() && chat.equals(selected)
                && matchesThread(thread, operation);
        }

        boolean matchesSnapshot(JSONObject state, String operation) {
            if (!ChatCatalog.contains(state, computer.fingerprint, chat)
                    || !chat.equals(state.optString("selectedThreadId", chat))) return false;
            JSONObject thread = MobileState.rowById(state.optJSONArray("threads"), chat);
            return MobileState.unavailableReason(state, thread, false).isEmpty() && matchesThread(thread, operation);
        }

        private boolean matchesThread(JSONObject thread, String operation) {
            if (thread == null || !chat.equals(thread.opt("id")) || messageId.isEmpty()) return false;
            JSONArray queue = thread.optJSONArray("queuedMessages");
            if (queue == null) return false;
            boolean resume = "queue-resume".equals(operation);
            JSONObject row = resume ? queue.optJSONObject(0) : MobileState.rowById(queue, messageId);
            if (row == null || !messageId.equals(row.opt("id")) || !text.equals(row.optString("text"))) return false;
            if (resume) return MobileState.canResumeQueue(thread, row);
            return MobileState.queueMessageAvailable(row) && (!"queue-send-now".equals(operation) || thread.optBoolean("ready"));
        }
    }

    private boolean checkQueueTarget(QueueTarget target, String operation) {
        String blocked = MobileState.unavailableReason(currentState, currentThread, isSending());
        if (!blocked.isEmpty()) {
            ui.toast(blocked);
            return false;
        }
        // The service publishes the next snapshot before its broadcast reaches the UI.
        JSONObject latest = SessionService.latest;
        if (!target.matches(api, selectedThreadId, currentThread, operation)
                || latest != null && latest != currentState && !target.matchesSnapshot(latest, operation)) {
            ui.toast("会话或排队消息已变化，请重新打开队列");
            return false;
        }
        return true;
    }

    private JSONObject queueRequest(QueueTarget target, String operation) {
        if (!checkQueueTarget(target, operation)) return null;
        return TaskPanel.fields("op", operation, "threadId", target.chat(), "messageId", target.messageId());
    }

    private void queueDialog() {
        if (api == null || currentThread == null || !selectedThreadId.equals(currentThread.opt("id"))) return;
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

        boolean available = MobileState.unavailableReason(currentState, currentThread, isSending()).isEmpty();
        JSONObject head = messages.optJSONObject(0);
        if (MobileState.activeTurnId(currentThread).isEmpty() && head != null) {
            QueueTarget first = new QueueTarget(api, selectedThreadId, head);
            Button resume = ui.button("继续执行队列（从第一条开始）");
            items.addView(resume);
            resume.setEnabled(available && MobileState.canResumeQueue(currentThread, head));
            if (!currentThread.optBoolean("queueResumeSupported")) {
                items.addView(ui.text("请更新电脑插件与实时聊天兼容桥后继续队列。", 12, ui.muted));
            }
            resume.setOnClickListener(v -> {
                JSONObject request = queueRequest(first, "queue-resume");
                if (request == null) return;
                resume.setEnabled(false);
                command(request, false, dialog::dismiss, () -> resume.setEnabled(true));
            });
        }

        for (int i = 0; i < messages.length(); i++) {
            JSONObject message = messages.optJSONObject(i);
            if (message == null) continue;
            QueueTarget target = new QueueTarget(api, selectedThreadId, message);
            boolean editable = available && MobileState.queueMessageAvailable(message);

            LinearLayout card = ui.vertical();
            card.setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12));
            card.setBackground(ui.cardSurface(38, 38, 38, 18));
            TextView label = ui.text((i + 1) + ". " + target.text(), 14, ui.foreground);
            label.setMaxLines(6);
            card.addView(label);

            LinearLayout rowTop = new LinearLayout(this);
            rowTop.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams topSpace = new LinearLayout.LayoutParams(-1, -2);
            topSpace.topMargin = ui.dp(8);
            card.addView(rowTop, topSpace);

            addQueueActionButton(rowTop, "立即发送", true, editable, false, v -> {
                JSONObject request = queueRequest(target, "queue-send-now");
                if (request != null) command(request, false, dialog::dismiss);
            });
            addQueueActionButton(rowTop, "编辑", false, editable, true, v -> {
                if (checkQueueTarget(target, "queue-edit")) editQueuedDialog(target, dialog);
            });

            LinearLayout rowBottom = new LinearLayout(this);
            rowBottom.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams bottomSpace = new LinearLayout.LayoutParams(-1, -2);
            bottomSpace.topMargin = ui.dp(8);
            card.addView(rowBottom, bottomSpace);

            addQueueActionButton(rowBottom, "撤回编辑", false, editable && !target.text().isEmpty(), false, v -> {
                JSONObject request = queueRequest(target, "queue-remove");
                if (request == null) return;
                TextDrafts owner = drafts;
                if (owner == null || !owner.computer.equals(api.fingerprint) || !owner.canRecall(target.chat())) {
                    ui.toast("请等待原会话草稿加载完成后再撤回");
                    return;
                }
                command(request, false, () -> {
                    dialog.dismiss();
                    restoreQueuedText(owner, target);
                });
            });
            addQueueActionButton(rowBottom, "移出队列", false, editable, true, v -> {
                JSONObject request = queueRequest(target, "queue-remove");
                if (request != null) command(request, false, dialog::dismiss);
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

    private boolean canEditHistory(JSONObject message) {
        return api != null && currentState != null && currentState.optBoolean("online") && !isSending()
            && selectedThreadId.equals(message.optString("threadId")) && ChatRows.canEditHistory(currentThread, message);
    }

    private void editHistoryDialog(JSONObject message) {
        if (!canEditHistory(message)) {
            ui.toast("会话状态已变化，请等待同步后重试");
            return;
        }
        String latest = ChatRows.latestTurnId(currentThread);
        RemoteApi computer = api;
        String original = ChatRows.userText(message.optString("text"));
        LinearLayout panel = ui.vertical();
        panel.setPadding(ui.dp(20), ui.dp(8), ui.dp(20), 0);
        EditText input = ui.field("输入修改后的消息");
        input.setSingleLine(false);
        input.setMinLines(2);
        input.setMaxLines(7);
        input.setGravity(Gravity.TOP | Gravity.START);
        input.setText(original);
        input.setSelection(original.length());
        panel.addView(input);
        TextView effect = ui.text("发送后将从这轮重新生成，替换本轮回复和之后的对话。电脑上的文件改动会保留。", 13, ui.muted);
        effect.setTextIsSelectable(false);
        panel.addView(effect);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("编辑消息").setView(panel)
            .setNegativeButton("取消", null).setPositiveButton("修改并发送", null).create();
        dialog.setOnShowListener(ignored -> {
            Button submit = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            submit.setOnClickListener(view -> {
                String updated = input.getText().toString();
                if (updated.trim().isEmpty() || original.equals(updated)) {
                    input.setError(original.equals(updated) ? "请先修改消息" : "请输入消息内容");
                    return;
                }
                if (api != computer || !canEditHistory(message) || !latest.equals(ChatRows.latestTurnId(currentThread))) {
                    effect.setText("模型正在工作或历史已变化，请核对最新对话后重新编辑。");
                    return;
                }
                try {
                    JSONObject payload = new JSONObject().put("op", "history-edit").put("threadId", message.getString("threadId"))
                        .put("turnId", message.getString("turnId")).put("messageId", message.getString("id"))
                        .put("latestTurnId", latest).put("confirmReplace", true).put("text", updated);
                    submit.setEnabled(false);
                    input.setEnabled(false);
                    command(payload, false, dialog::dismiss, () -> {
                        input.setEnabled(true);
                        submit.setEnabled(true);
                    });
                } catch (Exception error) {
                    ui.toast(ui.error(error));
                }
            });
            input.requestFocus();
        });
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        ui.showChatDialog(dialog);
    }

    private void editQueuedDialog(QueueTarget target, Dialog parentDialog) {
        LinearLayout container = ui.vertical();
        container.setPadding(ui.dp(20), ui.dp(8), ui.dp(20), 0);
        EditText input = ui.field("输入修改后的内容");
        input.setSingleLine(false);
        input.setMaxLines(6);
        input.setText(target.text());
        input.setSelection(input.getText().length());
        container.addView(input);

        AlertDialog dialog = new AlertDialog.Builder(this)
            .setTitle("编辑排队消息")
            .setView(container)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存", null).create();
        dialog.setOnShowListener(ignored -> {
            Button save = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            save.setOnClickListener(view -> {
                JSONObject payload = queueRequest(target, "queue-edit");
                if (payload == null) return;
                String updated = input.getText().toString();
                if (updated.trim().isEmpty()) {
                    input.setError("请输入消息内容");
                    return;
                }
                try {
                    payload.put("text", updated);
                    save.setEnabled(false);
                    input.setEnabled(false);
                    command(payload, false, () -> {
                        dialog.dismiss();
                        parentDialog.dismiss();
                        ui.toast("已更新排队消息");
                    }, () -> {
                        input.setEnabled(true);
                        save.setEnabled(true);
                    });
                } catch (Exception e) {
                    ui.toast(ui.error(e));
                }
            });
        });
        ui.showChatDialog(dialog);
    }

    private void restoreQueuedText(TextDrafts owner, QueueTarget target) {
        if (owner != drafts || !owner.recall(target.chat(), target.text())) return;
        if (!target.chat().equals(selectedThreadId) || composer == null || connectionGuideVisible) {
            ui.toast("已撤回到原会话草稿");
            return;
        }
        displayDraft();
        composer.setSelection(Math.min(target.text().length(), composer.length()));
        composer.requestFocus();
        ui.toast("已撤回到输入框");
    }

    private String connectionStatusText(JSONObject state, JSONObject thread) {
        if (SessionService.phase == SessionService.ConnectionPhase.CONNECTING
                || SessionService.phase == SessionService.ConnectionPhase.WAITING
                || SessionService.phase == SessionService.ConnectionPhase.PAUSED) {
            return SessionService.message;
        }
        if (SessionService.phase == SessionService.ConnectionPhase.ERROR) {
            return "连接失败 · " + SessionService.message;
        }
        if (state == null || !state.optBoolean("online")) {
            return SessionService.message + " · 显示本地保存记录";
        }
        if (thread == null) {
            return SessionService.message.isEmpty() ? "正在加载所选聊天历史…" : SessionService.message;
        }
        if (!thread.optBoolean("ready")) {
            return SessionService.message.isEmpty() ? "聊天状态同步中 · 任务状态待确认" : SessionService.message;
        }
        String stopSummary = MobileState.turnStopSummary(thread);
        if (thread.optJSONArray("approvals") != null && thread.optJSONArray("approvals").length() > 0) return "等待审批";
        if (thread.optJSONArray("questions") != null && thread.optJSONArray("questions").length() > 0) return "等待回复";
        if (ConversationStatus.working(thread)) return "正在处理";
        if (!MobileState.terminalStatusReady(thread)
                && (thread.optBoolean("historyPending") || !thread.optBoolean("historyReady", true))) {
            return "已连接电脑 · 历史补充中";
        }
        if (!stopSummary.isEmpty()) return stopSummary;
        return "已连接电脑";
    }

    private void updateNetworkPathIndicator(JSONObject state) {
        String summary = connectionStatusText(state, currentThread);
        if (currentThread != null && !SessionService.cacheFailure.isEmpty()) summary += " · " + SessionService.message;
        String mode = NetworkSettings.preferences(this).getString("networkMode", "lan");
        boolean online = state != null && state.optBoolean("online") &&
            SessionService.phase != SessionService.ConnectionPhase.CONNECTING &&
            SessionService.phase != SessionService.ConnectionPhase.WAITING &&
            SessionService.phase != SessionService.ConnectionPhase.PAUSED &&
            SessionService.phase != SessionService.ConnectionPhase.ERROR;
        String label = NetworkSettings.connectionLabel(summary, mode, online,
            state == null ? null : state.optJSONObject("networkPath"));
        if (UiKit.setPlainText(status, label)) status.setContentDescription(label + "，切换连接方式");
    }

    private boolean bridgeUnavailable(JSONObject thread) {
        return thread != null && selectedThreadId.equals(thread.optString("id"))
            && MobileState.bridgeUnavailable(thread);
    }

    private void render(JSONObject state) throws Exception {
        if (api == null || state == null || !api.fingerprint.equals(state.optString("computer"))) return;
        if (connectionGuideVisible) {
            currentState = state;
            return;
        }
        boolean backOnline = state.optBoolean("online") && (currentState == null || !currentState.optBoolean("online"));
        currentState = state;
        if (backOnline && api != null && api.fingerprint.equals(state.optString("computer"))) {
            if (attachments != null) attachments.connected(api.fingerprint);
            chatFiles.connected(api);
        }
        if (!selectedThreadId.isEmpty() && selectedThreadId.equals(state.optString("recoveredSelectionFrom"))) {
            selectDraft(state.optString("selectedThreadId"));
        }
        if (appUpdates != null && api != null && state.optBoolean("online")) {
            appUpdates.desktop(state.optString("desktopVersion"), api.fingerprint);
        }

        JSONArray threads = state.optJSONArray("threads");
        if (threads == null) threads = new JSONArray();
        String sidebarComputer=state.optString("computer");
        if(!sidebarComputer.isEmpty() && (api==null||sidebarComputer.equals(api.fingerprint))){
            sidebarStatus.bind(sidebarComputer);
            sidebarStatus.observeThreads(threads);
        }
        if (selectedThreadId.isEmpty()) selectDraft(state.optString("selectedThreadId"));
        if (selectedThreadId.isEmpty() && threads.length() > 0 && state.optString("recoveredSelectionFrom").isEmpty()) {
            selectDraft(threads.getJSONObject(0).getString("id"));
        }
        prepareReading(state.optString("computer"));

        String nextHistoryKey=state.optString("computer")+"/"+selectedThreadId;
        JSONObject lastDisplayedThread = historyKey.equals(nextHistoryKey) ? currentThread : null;
        currentThread = null;
        for (int i = 0; i < threads.length(); i++) {
            if (threads.getJSONObject(i).getString("id").equals(selectedThreadId)) {
                currentThread = threads.getJSONObject(i);
            }
        }
        if (currentThread != null) {
            JSONObject visibleThread = MobileState.forDisplay(currentThread, state.optString("selectedThreadId", selectedThreadId),
                SessionService.phase == SessionService.ConnectionPhase.CONNECTING, lastDisplayedThread);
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
            if (currentThread.optBoolean("ready")) openingChat = "";
            ModelChange change = modelChanges.get(selectedThreadId);
            if (change != null && !change.alreadySelected && change.owner == api && change.epoch == generation
                    && state.optBoolean("online") && api.fingerprint.equals(state.optString("computer"))
                    && ModelPresentation.appliedToThread(change.request, currentThread)) {
                change.finish(null);
            }
        }
        if(!historyKey.equals(nextHistoryKey))resetHistory(nextHistoryKey);
        if((olderPage!=null||olderChannel!=null)&&currentThread!=null&&currentThread.has("turnOrder")
                &&currentThread.optBoolean("historyReady")&&!currentThread.optBoolean("historyPartial"))resetHistory(nextHistoryKey);
        if(olderPage!=null){
            olderPage=MobileState.advancePage(olderPage,currentThread);
            if(olderPage==null){
                Diagnostics.recordEvent("history.window.disconnected");
                resetHistory(nextHistoryKey);
            }
        }
        renderGate.selectChat(currentThread == null ? "" : currentThread.optString("id"));
        String diagnosticChat = currentThread == null ? "" : currentThread.optString("id");
        if (!diagnosticChat.equals(diagnosticSelectedChat)) {
            diagnosticSelectedChat = diagnosticChat;
            Diagnostics.recordEvent("chat.selected");
        }
        Diagnostics.recordState("task", diagnosticTaskState(currentThread));
        if (currentThread != null) {
            String computer = api == null ? state.optString("computer") : api.fingerprint;
            ConversationUnread.markRead(this, computer, selectedThreadId);
        }

        updateConnectionDot();
        if (connectionProgress != null) {
            connectionProgress.setVisibility(SessionService.phase == SessionService.ConnectionPhase.CONNECTING ? View.VISIBLE : View.GONE);
        }
        updateUsageIndicator();
        updateQuestionCards();
        if (taskPanel != null) taskPanel.bind(api.fingerprint, selectedThreadId, currentThread, state);
        updateNetworkPathIndicator(state);

        if (currentThread == null) {
            transcriptSearch.close();
            chatAdapter.richHints.clear();
            preserveReadingBeforeReplacement(null);
            rowHistory = null;
            setButtons(false);
            updateUsageStrip();
            ChatRows.Row pending = ChatRows.awaitingThread(state, selectedThreadId);
            UiKit.setPlainText(selectChat, pending.data.optString("name", "Codex"));
            ((PowerLabel) modelChoice).showModel("", "", false);
            renderRevision++;
            renderHandler.removeCallbacks(prepareRows);
            renderHandler.removeCallbacks(flushRows);
            deferredRows = null;
            listScrolling = false;
            List<ChatRows.Row> placeholder = Collections.singletonList(pending);
            if (!chatAdapter.unchangedOrPatched(placeholder)) {
                chatAdapter.clearRichCache();
                scroll.contentWillChange();
                chatAdapter.replace(placeholder);
                scroll.showPosition(0, 0);
            }
            jumpRail.entries(Collections.emptyList());
            jumpRail.cancel();
            railChat = "";
            displayedChat = "";
            return;
        }

        UiKit.setPlainText(selectChat, currentThread.optString("name", "Codex"));
        updateSearchPaging();

        setButtons(currentThread.optBoolean("ready"));
        if (backOnline && selectedThreadId.equals(displayedChat)) {
            for (int i = 0; i < scroll.getChildCount(); i++) {
                PreviewWebView.visit(scroll.getChildAt(i), PreviewWebView::onPreviewRestored);
            }
        }
        updateUsageStrip();
        modelPicker.loadModels(false);

        renderRevision++;
        if(olderPage==null&&!historyFailed&&currentThread.optBoolean("historyPartial"))loadOlder(false);
        if (!currentThread.optString("id").equals(displayedChat)) {
            deferredRows = null;
            renderHandler.removeCallbacks(prepareRows);
            renderHandler.post(prepareRows);
        } else if (RenderGate.replyChanged(lastDisplayedThread, currentThread)
                || "正在执行工具…".equals(currentThread.optJSONObject("activity") == null ? "" : currentThread.optJSONObject("activity").optString("label"))) {
            renderHandler.removeCallbacks(prepareRows);
            scheduleRows();
        } else if (!renderHandler.hasCallbacks(prepareRows)) {
            renderHandler.postDelayed(prepareRows, 100);
        }
    }

    private static String diagnosticTaskState(JSONObject thread) {
        if (thread == null) return "unknown";
        if (!thread.optBoolean("ready")) return "unconfirmed";
        JSONArray approvals = thread.optJSONArray("approvals");
        if (approvals != null && approvals.length() > 0) return "waiting_approval";
        JSONArray questions = thread.optJSONArray("questions");
        if (questions != null && questions.length() > 0) return "waiting_reply";
        if (!MobileState.activeTurnId(thread).isEmpty()) return "running";
        if (!MobileState.terminalStatusReady(thread)) return "unconfirmed";
        if ("systemError".equals(thread.optString("runtimeStatus"))) return "failed";
        JSONArray turns = thread.optJSONArray("turns");
        JSONObject last = turns == null || turns.length() == 0 ? null : turns.optJSONObject(turns.length() - 1);
        if (last == null) return "idle";
        switch (last.optString("status")) {
            case "inProgress": return "running";
            case "completed": return "completed";
            case "failed": return "failed";
            case "interrupted":
            case "cancelled": return "stopped";
            default:
                JSONArray queued = thread.optJSONArray("queuedMessages");
                return queued != null && queued.length() > 0 ? "pending" : "idle";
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
        if (generation == questionGeneration && signature.equals(questionSignature) && chat.equals(questionChat)) return;
        questionGeneration = generation;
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
        JSONObject value = SessionService.usage;
        if (api == null || value == null || !api.fingerprint.equals(value.optString("computer"))
            || !value.optString("threadId").equals(selectedThreadId)) return null;
        String model = currentThread == null ? "" : currentThread.optString("model");
        String selected = value.optString("selectedModel");
        return !model.isEmpty() && !selected.isEmpty() && !model.equals(selected) ? null : value;
    }

    private void chooseAccess(){
        if(currentThread==null||isSending())return;
        String chat=selectedThreadId;
        String[] modes={"readOnly","workspaceWrite","dangerFullAccess"};
        String[] names={"只读","工作区写入","完全访问"};
        String before=currentThread.optString("accessMode");
        android.widget.PopupMenu menu=new android.widget.PopupMenu(this,access);
        for(int i=0;i<modes.length;i++)menu.getMenu().add(1,i,i,names[i]).setCheckable(true).setChecked(modes[i].equals(before));
        menu.setOnMenuItemClickListener(item->{
            String next=modes[item.getItemId()];
            if(chat.equals(selectedThreadId)&&!next.equals(before))
                command(TaskPanel.fields("op","access","threadId",chat,"accessMode",next,"previousMode",before),false);
            return true;
        });
        menu.show();
    }
    private void dismissContext() {
        if (contextDialog != null) contextDialog.dismiss();
        contextDialog = null;
    }

    private TaskPanel.CompactTarget compactTarget() {
        if (api == null || !visible || connectionGuideVisible
                || !MobileState.unavailableReason(currentState, currentThread, isSending()).isEmpty()
                || SessionService.archives.hides(api.fingerprint, selectedThreadId)) return null;
        return TaskPanel.CompactTarget.capture(currentThread, SessionService.latest, api.fingerprint, selectedThreadId,
            generation, renderGate.selectionGeneration());
    }

    private void showContext() {
        if (currentThread == null || !selectedThreadId.equals(currentThread.opt("id"))) return;
        TaskPanel.CompactTarget target = compactTarget();
        AlertDialog.Builder dialog = new AlertDialog.Builder(this).setTitle("上下文与性能")
            .setMessage(UsagePresentation.contextOverview(currentThread)).setPositiveButton("关闭", null);
        if (target != null) dialog.setNeutralButton("压缩上下文", (d, i) -> confirmCompact(target));
        contextDialog = ui.showChatDialog(dialog);
    }

    private void confirmCompact(TaskPanel.CompactTarget target) {
        if (target == null || !target.equals(compactTarget())) {
            ui.toast("请确认聊天可写、已同步且没有正在执行的任务");
            return;
        }
        contextDialog = ui.showChatDialog(new AlertDialog.Builder(this).setTitle("压缩上下文")
            .setMessage(UsagePresentation.contextOverview(currentThread))
            .setNegativeButton("取消", null).setPositiveButton("压缩", (d, i) -> {
                if (!target.equals(compactTarget())) {
                    ui.toast("聊天状态已变化，请重新确认");
                    return;
                }
                command(TaskPanel.fields("op", "compact", "threadId", target.chat()), false, null, null,
                    result -> ui.toast("已提交压缩请求"));
            }));
    }

    private void updateUsageStrip() {
        if (usageStrip == null || taskPanel==null) return;
        JSONObject usage=UsagePresentation.latestTurnUsage(currentThread);
        String stats=UsagePresentation.composerStatusText(usage,taskPanel.liveContextPercent());
        if (stats.isEmpty() && currentThread != null) {
            JSONObject tasks = currentThread.optJSONObject("tasks");
            if (tasks != null && tasks.optJSONObject("compaction") != null) stats = "上下文 · 压缩记录";
        }
        UiKit.setPlainText(usageStrip, stats);
        usageStrip.setVisibility(planPromptActive ? View.GONE : (stats.isEmpty()?View.INVISIBLE:View.VISIBLE));
        String permission=currentThread==null?"":currentThread.optString("accessMode");
        UiKit.setPlainText(access, switch(permission){
            case "dangerFullAccess" -> "完全访问";
            case "workspaceWrite" -> "工作区";
            case "readOnly" -> "只读";
            default -> "";
        });
        access.setVisibility(planPromptActive || access.length()==0?View.GONE:View.VISIBLE);
    }

    private String usageScope() {
        return getPreferences(MODE_PRIVATE).getString("usageScope", UsagePresentation.SCOPE_ALL_TODAY);
    }

    private String usageGroup() {
        return getPreferences(MODE_PRIVATE).getString("usageGroup", UsagePresentation.GROUP_PROVIDER);
    }

    private void setUsageScope(String scope) {
        getPreferences(MODE_PRIVATE).edit().putString("usageScope", scope).apply();
        updateUsageModeButtons();
        updateUsageIndicator();
    }

    private void setUsageGroup(String group) {
        getPreferences(MODE_PRIVATE).edit().putString("usageGroup", group).apply();
        updateUsageModeButtons();
        updateUsageIndicator();
    }

    private Button usageSegmentButton(String label) {
        Button button = new Button(this);
        button.setText(label);
        button.setTextSize(12);
        button.setAllCaps(false);
        button.setSingleLine(true);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(0);
        button.setMinimumHeight(0);
        button.setPadding(ui.dp(6), 0, ui.dp(6), 0);
        return button;
    }

    private void styleUsageSegment(Button button, boolean selected) {
        if (button == null) return;
        if (selected) {
            button.setBackground(ui.pressable(ui.rounded(ui.accent, 10), 10, true));
            button.setTextColor(ui.background);
            button.setTypeface(null, Typeface.BOLD);
        } else {
            button.setBackground(ui.pressable(ui.rounded(Color.TRANSPARENT, 10), 10, false));
            button.setTextColor(ui.muted);
            button.setTypeface(null, Typeface.NORMAL);
        }
    }

    private void updateUsageModeButtons() {
        String scope = usageScope();
        String group = usageGroup();
        styleUsageSegment(usageTokensBtn, UsagePresentation.VIEW_TOKENS.equals(usageMode));
        styleUsageSegment(usageBalanceBtn, UsagePresentation.VIEW_BALANCE.equals(usageMode));
        styleUsageSegment(usageAllTodayBtn, UsagePresentation.SCOPE_ALL_TODAY.equals(scope));
        styleUsageSegment(usageChatTodayBtn, UsagePresentation.SCOPE_CHAT_TODAY.equals(scope));
        styleUsageSegment(usageChatTotalBtn, UsagePresentation.SCOPE_CHAT_TOTAL.equals(scope));
        styleUsageSegment(usageByProviderBtn, UsagePresentation.GROUP_PROVIDER.equals(group));
        styleUsageSegment(usageByModelBtn, UsagePresentation.GROUP_MODEL.equals(group));
        if (usageScopeRow != null) usageScopeRow.setVisibility(UsagePresentation.VIEW_TOKENS.equals(usageMode) ? View.VISIBLE : View.GONE);
        if (usageGroupRow != null) usageGroupRow.setVisibility(UsagePresentation.VIEW_TOKENS.equals(usageMode) ? View.VISIBLE : View.GONE);
    }

    private void setUsageMode(String mode) {
        usageMode = mode;
        updateUsageModeButtons();
        fillUsageDetails(visibleUsage(), currentState != null && currentState.optBoolean("online"));
        if (usagePopup != null) AnchoredMenu.resize(this, usageBadge, usagePopup.getContentView(), usagePopup);
    }

    private void updateUsageIndicator() {
        JSONObject value = visibleUsage();
        String provider = UsagePresentation.currentProvider(value);
        if (currentThread != null && modelChoice != null) {
            String label = ModelPresentation.displayModel(currentThread.optString("model"), provider);
            ((PowerLabel) modelChoice).showModel(label, currentThread.optString("reasoningEffort"),
                "priority".equals(currentThread.optString("serviceTier")));
        }
        boolean online = currentState != null && currentState.optBoolean("online");
        if (usageBadge != null) {
            UiKit.setPlainText(usageBadge, UsagePresentation.balanceBadgeText(value));
            UiKit.setDescription(usageBadge, (provider.isEmpty() ? "查看余额" : "查看" + provider + "余额") + "与 Token 消耗统计");
            usageBadge.setAlpha(!online || value == null || value.optBoolean("stale") ? 0.65f : 1f);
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
        if (UsagePresentation.VIEW_BALANCE.equals(usageMode)) {
            fillBalanceDetails(value, online);
            return;
        }
        String scope = usageScope();
        String group = usageGroup();
        JSONObject stats = UsagePresentation.statsForScope(value, scope);
        if (stats != null) {
            String chatName = currentThread == null ? "当前聊天" : currentThread.optString("name", "当前聊天");
            String scopeLabel = UsagePresentation.SCOPE_CHAT_TODAY.equals(scope) ? "今日本聊 · " + chatName
                : UsagePresentation.SCOPE_CHAT_TOTAL.equals(scope) ? "本聊累计 · " + chatName
                : stats.optString("date", "今天") + " · 全部聊天";
            long total = stats.optLong("totalTokens");
            long input = stats.optLong("inputTokens");
            long cached = stats.optLong("cachedInputTokens");
            long output = stats.optLong("outputTokens");
            long calls = stats.optLong("calls");
            usageSummary.setText(
                scopeLabel + "\n共 " + UsagePresentation.fullCount(total) + " tokens（" + calls + " 次）\n"
                    + "输入 " + UsagePresentation.fullCount(input)
                    + " · 缓存 " + UsagePresentation.fullCount(cached)
                    + " (" + UsagePresentation.percentText(stats.optDouble("cacheHitPercent")) + ")"
                    + " · 输出 " + UsagePresentation.fullCount(output)
            );
            usageBreakdown.removeAllViews();
            JSONArray providers = stats.optJSONArray("providers");
            if (UsagePresentation.GROUP_MODEL.equals(group)) {
                List<JSONObject> models = UsagePresentation.aggregateModels(providers);
                if (models.isEmpty()) {
                    usageBreakdown.addView(ui.text("该维度下暂无模型调用记录。", 13, ui.muted));
                } else {
                    for (int i = 0; i < models.size(); i++) {
                        JSONObject m = models.get(i);
                        LinearLayout box = ui.vertical();
                        box.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10));
                        box.setBackground(ui.cardSurface(48, 48, 52, 14));
                        TextView mTitle = ui.text(m.optString("model", "未知模型") + "  ·  " + UsagePresentation.fullCount(m.optLong("totalTokens")), 13, ui.foreground);
                        mTitle.setTypeface(null, Typeface.BOLD);
                        box.addView(mTitle);
                        box.addView(ui.text(
                            "输入 " + UsagePresentation.compactCount(m.optLong("inputTokens"))
                                + " · 缓存 " + UsagePresentation.percentText(m.optDouble("cacheHitPercent"))
                                + " · 输出 " + UsagePresentation.compactCount(m.optLong("outputTokens"))
                                + " · " + m.optLong("calls") + " 次",
                            11,
                            ui.muted
                        ));
                        LinearLayout.LayoutParams space = new LinearLayout.LayoutParams(-1, -2);
                        if (i > 0) space.topMargin = ui.dp(8);
                        usageBreakdown.addView(box, space);
                    }
                }
            } else if (providers == null || providers.length() == 0) {
                usageBreakdown.addView(ui.text("该维度下暂无模型调用记录。", 13, ui.muted));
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
            usageSummary.setText(UsagePresentation.SCOPE_ALL_TODAY.equals(scope)
                ? "暂未取得今日 Token 统计，请保持电脑连接。"
                : "暂未取得当前聊天的 Token 统计，请稍候刷新。");
            usageBreakdown.removeAllViews();
            if (value != null && (value.optJSONObject("primary") != null || value.optJSONObject("secondary") != null)) {
                usageBreakdown.addView(ui.text("外环 · " + usageLine(value.optJSONObject("primary"), "短周期"), 13, SHORT_QUOTA_COLOR));
                usageBreakdown.addView(ui.text("内环 · " + usageLine(value.optJSONObject("secondary"), "长周期"), 13, LONG_QUOTA_COLOR));
            }
        }
        updateUsageTimestamp(value, online);
    }

    private void fillBalanceDetails(JSONObject value, boolean online) {
        String provider = UsagePresentation.currentProvider(value);
        boolean hasCodexQuota = value != null && (value.optJSONObject("primary") != null || value.optJSONObject("secondary") != null);
        if (provider.isEmpty() && hasCodexQuota && !value.has("currentProvider")) provider = "Codex";
        usageSummary.setText(provider.isEmpty() ? "当前供应商尚未识别" : "当前供应商 · " + provider);
        usageBreakdown.removeAllViews();
        JSONObject balance = value == null ? null : value.optJSONObject("balance");
        String amount = UsagePresentation.balanceAmount(balance);
        String kind = balance == null ? "" : balance.optString("kind");
        if (!amount.isEmpty()) {
            String caption = "subscription".equals(kind) ? "订阅剩余额度" : "keyQuota".equals(kind) ? "Key 剩余额度" : "账户余额";
            usageBreakdown.addView(ui.text(caption + " · " + balance.optString("currency"), 13, ui.muted));
            TextView amountView = ui.text(amount, 26, ui.foreground);
            amountView.setTypeface(null, Typeface.BOLD);
            amountView.setPadding(0, ui.dp(6), 0, ui.dp(12));
            usageBreakdown.addView(amountView);
            if (!value.optString("currentModel").isEmpty()) usageBreakdown.addView(ui.text(value.optString("currentModel"), 13, ui.muted));
        } else if ("percentage".equals(kind)) {
            String planName = balance.optString("planName", "").trim();
            if (!planName.isEmpty()) usageBreakdown.addView(ui.text(planName, 14, ui.foreground));
            if (balance.opt("dailyUsedPercent") instanceof Number && Double.isFinite(balance.optDouble("dailyUsedPercent"))) {
                double used = balance.optDouble("dailyUsedPercent");
                usageBreakdown.addView(ui.text("日已用 " + String.format(Locale.US, "%.1f%%", used)
                    + "（剩余 " + UsagePresentation.remainingPercent(used) + "%）", 13, ui.foreground));
            }
            if (balance.opt("weeklyUsedPercent") instanceof Number && Double.isFinite(balance.optDouble("weeklyUsedPercent"))) {
                double used = balance.optDouble("weeklyUsedPercent");
                usageBreakdown.addView(ui.text("周已用 " + String.format(Locale.US, "%.1f%%", used)
                    + "（剩余 " + UsagePresentation.remainingPercent(used) + "%）", 13, ui.foreground));
            }
            String expiresAt = balance.optString("expiresAt", "").trim();
            if (!expiresAt.isEmpty()) {
                String clean = expiresAt.replace('T', ' ');
                if (clean.length() > 16) clean = clean.substring(0, 16);
                usageBreakdown.addView(ui.text("到期时间 · " + clean, 12, ui.muted));
            }
        } else if ("error".equals(kind)) {
            String errorText = UsagePresentation.balanceErrorText(balance);
            usageBreakdown.addView(ui.text("暂未取得「" + provider + "」的余额数据。", 13, ui.foreground));
            if (!errorText.isEmpty()) {
                TextView detail = ui.text(errorText, 12, ui.muted);
                detail.setPadding(0, ui.dp(6), 0, 0);
                usageBreakdown.addView(detail);
            }
        } else if ("unlimited".equals(kind)) {
            usageBreakdown.addView(ui.text("当前 Key 不限额，供应商未返回账户余额。", 13, ui.muted));
        } else if ("expired".equals(kind)) {
            usageBreakdown.addView(ui.text("供应商报告当前 Key 已失效。", 13, ui.muted));
        } else if (UsagePresentation.isCodexProvider(provider) && hasCodexQuota) {
            usageBreakdown.addView(ui.text("Codex 账号剩余额度", 13, ui.foreground));
            JSONObject primary = value.optJSONObject("primary");
            JSONObject secondary = value.optJSONObject("secondary");
            if (primary != null) usageBreakdown.addView(ui.text("短周期 · " + usageLine(primary, "额度窗口"), 13, SHORT_QUOTA_COLOR));
            if (secondary != null) usageBreakdown.addView(ui.text("长周期 · " + usageLine(secondary, "额度窗口"), 13, LONG_QUOTA_COLOR));
        } else if (!UsagePresentation.currentProvider(value).isEmpty()) {
            usageBreakdown.addView(ui.text("暂未取得「" + provider + "」的余额数据。", 13, ui.muted));
        } else {
            usageBreakdown.addView(ui.text("暂未取得余额数据，请保持电脑连接并完成一次模型调用。", 13, ui.muted));
        }
        updateUsageTimestamp(value, online);
    }

    private void updateUsageTimestamp(JSONObject value, boolean online) {
        long at = value == null ? 0 : value.optLong("updatedAt");
        if (UsagePresentation.VIEW_BALANCE.equals(usageMode) && value != null && value.optJSONObject("balance") != null)
            at = value.optJSONObject("balance").optLong("updatedAt", at);
        usageUpdated.setText(
            value == null || !value.optBoolean("available") ? "暂未取得统计数据，请保持电脑连接。"
                : (!online ? "离线 · " : value.optBoolean("stale") ? "上次读取 · " : "更新于 ")
                + (at > 0 ? usageTimeFormat.format(new Date(at)) : "未知时间")
        );
    }

    private void usageDialog() {
        if (usagePopup != null) usagePopup.dismiss();
        if (api != null) {
            try {
                Intent refreshIntent = new Intent(this, SessionService.class).setAction("refresh-usage");
                if (!selectedThreadId.isEmpty()) refreshIntent.putExtra("threadId", selectedThreadId);
                startForegroundService(refreshIntent);
            } catch (Exception ignored) {}
        }
        LinearLayout card = ui.vertical();
        card.setPadding(ui.dp(18), ui.dp(16), ui.dp(18), ui.dp(16));
        card.setBackground(ui.cardSurface(37, 37, 39, 24));
        usageMode = UsagePresentation.VIEW_TOKENS;
        LinearLayout modes = new LinearLayout(this);
        modes.setPadding(ui.dp(4), ui.dp(4), ui.dp(4), ui.dp(4));
        modes.setBackground(ui.cardSurface(28, 28, 30, 14));
        usageTokensBtn = usageSegmentButton("Token 消耗统计");
        usageBalanceBtn = usageSegmentButton("余额");
        usageTokensBtn.setOnClickListener(v -> setUsageMode(UsagePresentation.VIEW_TOKENS));
        usageBalanceBtn.setOnClickListener(v -> setUsageMode(UsagePresentation.VIEW_BALANCE));
        modes.addView(usageTokensBtn, new LinearLayout.LayoutParams(0, ui.dp(36), 1));
        modes.addView(usageBalanceBtn, new LinearLayout.LayoutParams(0, ui.dp(36), 1));
        card.addView(modes);

        LinearLayout scopeRow = new LinearLayout(this);
        usageScopeRow = scopeRow;
        scopeRow.setPadding(ui.dp(4), ui.dp(4), ui.dp(4), ui.dp(4));
        scopeRow.setBackground(ui.cardSurface(28, 28, 30, 14));
        usageAllTodayBtn = usageSegmentButton("今日全部");
        usageChatTodayBtn = usageSegmentButton("今日本聊");
        usageChatTotalBtn = usageSegmentButton("本聊总计");
        usageAllTodayBtn.setOnClickListener(v -> setUsageScope(UsagePresentation.SCOPE_ALL_TODAY));
        usageChatTodayBtn.setOnClickListener(v -> setUsageScope(UsagePresentation.SCOPE_CHAT_TODAY));
        usageChatTotalBtn.setOnClickListener(v -> setUsageScope(UsagePresentation.SCOPE_CHAT_TOTAL));
        scopeRow.addView(usageAllTodayBtn, new LinearLayout.LayoutParams(0, ui.dp(34), 1));
        LinearLayout.LayoutParams scopeMid = new LinearLayout.LayoutParams(0, ui.dp(34), 1);
        scopeMid.leftMargin = ui.dp(4);
        scopeRow.addView(usageChatTodayBtn, scopeMid);
        LinearLayout.LayoutParams scopeEnd = new LinearLayout.LayoutParams(0, ui.dp(34), 1);
        scopeEnd.leftMargin = ui.dp(4);
        scopeRow.addView(usageChatTotalBtn, scopeEnd);
        LinearLayout.LayoutParams scopeRowParams = new LinearLayout.LayoutParams(-1, -2);
        scopeRowParams.topMargin = ui.dp(10);
        card.addView(scopeRow, scopeRowParams);

        LinearLayout groupRow = new LinearLayout(this);
        usageGroupRow = groupRow;
        groupRow.setPadding(ui.dp(4), ui.dp(4), ui.dp(4), ui.dp(4));
        groupRow.setBackground(ui.cardSurface(28, 28, 30, 14));
        usageByProviderBtn = usageSegmentButton("按供应商");
        usageByModelBtn = usageSegmentButton("按模型");
        usageByProviderBtn.setOnClickListener(v -> setUsageGroup(UsagePresentation.GROUP_PROVIDER));
        usageByModelBtn.setOnClickListener(v -> setUsageGroup(UsagePresentation.GROUP_MODEL));
        groupRow.addView(usageByProviderBtn, new LinearLayout.LayoutParams(0, ui.dp(32), 1));
        LinearLayout.LayoutParams groupEnd = new LinearLayout.LayoutParams(0, ui.dp(32), 1);
        groupEnd.leftMargin = ui.dp(4);
        groupRow.addView(usageByModelBtn, groupEnd);
        LinearLayout.LayoutParams groupRowParams = new LinearLayout.LayoutParams(-1, -2);
        groupRowParams.topMargin = ui.dp(8);
        card.addView(groupRow, groupRowParams);
        updateUsageModeButtons();

        usageSummary = ui.text("", 12, ui.accent);
        usageSummary.setPadding(0, ui.dp(10), 0, ui.dp(10));
        card.addView(usageSummary);

        ScrollView listScroll = new ScrollView(this);
        listScroll.setVerticalScrollBarEnabled(true);
        usageBreakdown = ui.vertical();
        listScroll.addView(usageBreakdown);
        int maxListHeight = Math.min(ui.dp(320), Math.max(ui.dp(92), getResources().getDisplayMetrics().heightPixels - ui.dp(310)));
        card.addView(listScroll, new LinearLayout.LayoutParams(-1, maxListHeight, 1));

        usageUpdated = ui.text("", 11, ui.muted);
        usageUpdated.setPadding(0, ui.dp(10), 0, 0);
        card.addView(usageUpdated);
        fillUsageDetails(visibleUsage(), currentState != null && currentState.optBoolean("online"));
        int popupWidth = Math.min(ui.dp(336), getResources().getDisplayMetrics().widthPixels - ui.dp(24));
        usagePopup = AnchoredMenu.show(this, usageBadge, card, popupWidth, false);
        usagePopup.setOnDismissListener(() -> {
            usagePopup = null;
            usageTokensBtn = null;
            usageBalanceBtn = null;
            usageScopeRow = null;
            usageGroupRow = null;
            usageSummary = null;
            usageBreakdown = null;
            usageUpdated = null;
            usageAllTodayBtn = null;
            usageChatTodayBtn = null;
            usageChatTotalBtn = null;
            usageByProviderBtn = null;
            usageByModelBtn = null;
        });
    }

    private View toolCard(JSONObject tool, String key) {
        LinearLayout card = ui.vertical();
        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setMinimumHeight(ui.dp(40));
        header.setPadding(ui.dp(8), 0, ui.dp(8), 0);
        header.setBackground(ui.pressable(ui.rounded(Color.TRANSPARENT, 10), 10, false));
        String type = tool.optString("toolType");
        boolean edit = "fileChange".equals(type);
        String symbol = edit ? "edit" : "webSearch".equals(type) ? "search"
            : type.startsWith("image") ? "image" : "terminal";
        ImageView icon = new ImageView(this);
        icon.setImageDrawable(new UiIcon(symbol, ui.muted));
        header.addView(icon, new LinearLayout.LayoutParams(ui.dp(16), ui.dp(16)));
        String label = ChatRows.toolLabel(tool);
        int red = palette.dark ? 0xffff918a : 0xffc03232;
        TextView title = ui.text(label, 13, "failed".equals(tool.optString("status")) ? red : ui.muted);
        title.setTextIsSelectable(false);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setPadding(ui.dp(9), ui.dp(7), 0, ui.dp(7));
        LinearLayout line = new LinearLayout(this);
        line.setGravity(Gravity.CENTER_VERTICAL);
        if (tool.optBoolean("live")) {
            ActivityStatusView running = new ActivityStatusView(ui);
            running.setPadding(ui.dp(5), 0, 0, 0);
            running.showActivity(label);
            line.addView(running, new LinearLayout.LayoutParams(-2, -2, 1));
        } else {
            line.addView(title, new LinearLayout.LayoutParams(-2, -2, 1));
        }
        String description = label;
        if (edit && "completed".equals(tool.optString("status")) && tool.optInt("changeCount") > 0 && tool.has("added")) {
            String added = " +" + tool.optInt("added"), removed = " -" + tool.optInt("removed");
            TextView plus = ui.text(added, 12, palette.dark ? 0xff62d9a0 : 0xff11844e);
            TextView minus = ui.text(removed, 12, red);
            plus.setTextIsSelectable(false);
            minus.setTextIsSelectable(false);
            line.addView(plus);
            line.addView(minus);
            description += added + removed;
        }
        header.addView(line, new LinearLayout.LayoutParams(-2, -2));
        card.addView(header);
        LinearLayout details = ui.vertical();
        details.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10));
        details.setBackground(ui.rounded(ui.surface(29, 29, 29), 12));
        card.addView(details);
        boolean expanded = expandedTools.contains(key);
        details.setVisibility(expanded ? View.VISIBLE : View.GONE);
        if (expanded) fillToolDetails(details, tool);
        final String action = description;
        header.setContentDescription((expanded ? "收起工具：" : "展开工具：") + action);
        header.setOnClickListener(v -> {
            scroll.contentWillChange();
            boolean open = details.getVisibility() != View.VISIBLE;
            if (open) {
                expandedTools.add(key);
                if (details.getChildCount() == 0) fillToolDetails(details, tool);
            } else expandedTools.remove(key);
            details.setVisibility(open ? View.VISIBLE : View.GONE);
            header.setContentDescription((open ? "收起工具：" : "展开工具：") + action);
        });
        return card;
    }

    private void fillToolDetails(LinearLayout details, JSONObject tool) {
        String input = tool.optString("input");
        String output = tool.optString("output");
        boolean picture = "imageView".equals(tool.optString("toolType"));
        if (picture) chatFiles.addViewedImage(details, tool.optJSONArray("files"), currentThread.optString("id"), api);
        if (!input.isEmpty()) toolText(details, picture ? "图片路径" : "输入", input);
        if (!output.isEmpty()) toolText(details, "输出", output);
        if (tool.has("exitCode")) details.addView(ui.text("退出码 " + tool.optInt("exitCode"), 12, ui.muted));
        if (!picture) chatFiles.add(details, tool.optJSONArray("files"), currentThread.optString("id"), api);
        if (tool.optBoolean("truncated") && api != null && !tool.optString("turnId").isEmpty()) {
            loadToolDetails(details, tool);
        } else if (tool.optBoolean("truncated")) details.addView(ui.text("记录较长，已显示部分内容。", 12, ui.muted));
        if (details.getChildCount() == 0) details.addView(ui.text("inProgress".equals(tool.optString("status")) ? "正在等待结果…" : "电脑端未返回更多详情。", 12, ui.muted));
    }

    private void loadToolDetails(LinearLayout details, JSONObject tool) {
        TextView load = ui.text("正在读取详细记录…", 12, ui.muted);
        details.addView(load);
        RemoteApi owner = api;
        String chat = currentThread.optString("id");
        String path = "/v1/tool-detail?threadId=" + Uri.encode(chat) + "&turnId=" + Uri.encode(tool.optString("turnId"))
            + "&itemId=" + Uri.encode(tool.optString("id"));
        worker.execute(() -> {
            try {
                JSONObject full = owner.call("GET", path, null, null);
                runOnUiThread(() -> {
                    if (api != owner || currentThread == null || !chat.equals(currentThread.optString("id")) || !details.isAttachedToWindow()) return;
                    scroll.contentWillChange();
                    details.removeAllViews();
                    fillToolDetails(details, full);
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    load.setText("详细记录暂时无法读取，点此重试");
                    load.setOnClickListener(v -> { details.removeAllViews(); fillToolDetails(details, tool); });
                });
            }
        });
    }

    private void cancelNavigation() {
        if (navigation != null) navigation.cancel();
        if (transcriptSearch != null) transcriptSearch.cancelJump();
    }

    private void clearReadingPositions() {
        readingPositions.clear();
        displayedChat = displayedComputer = "";
        previousViewedChat = lastViewedChat = "";
        navigation = null;
        resetHistory("");
    }

    private void prepareReading(String computer) {
        if (navigation != null && navigation.matches(computer, selectedThreadId)) return;
        saveReadingPosition();
        navigation = readingPositions.resume(computer, selectedThreadId);
    }

    private void saveReadingPosition() {
        if (navigation != null && navigation.matches(displayedComputer, displayedChat)
                && !navigation.pending() && scroll != null && chatAdapter != null
                && (scroll.followingResize() || chatAdapter.getCount() > 0)) {
            readingPositions.save(displayedComputer, displayedChat, chatAdapter.rows,
                scroll.readingPosition(), scroll.readingOffset(), displayedPages);
        }
    }

    private void preserveReadingBeforeReplacement(JSONObject next) {
        if (displayedChat.isEmpty() || navigation == null || !navigation.matches(displayedComputer, displayedChat)
                || !navigation.preserveBeforeReplacement(next)) return;
        saveReadingPosition();
        navigation = readingPositions.resume(displayedComputer, displayedChat);
    }

    private void restoreReadingPosition(PreparedRows prepared) {
        displayedPages = prepared.pages();
        if (navigation == null || !navigation.matches(displayedComputer, displayedChat)
                || !displayedChat.equals(selectedThreadId)) return;
        ReadingPositions.Jump jump = navigation.resolve(chatAdapter.rows, prepared.thread(), displayedPages,
            currentThread, historyPages, historyEnd);
        if (jump == ReadingPositions.Jump.OLDER) loadOlder(false);
        else if (jump != null) scroll.showPosition(jump.position(), jump.offset());
    }

    private void applyRows(PreparedRows prepared) {
        long applyStarted = SystemClock.elapsedRealtime();
        try {
            if (chatAdapter == null || currentThread == null) return;
            List<ChatRows.Row> rows = prepared.rows();
            chatAdapter.allRows = rows;
            taskPanel.history(rows);
            List<ChatRows.Row> transcript = ProcessRows.visible(rows, processChoices);
            String chat = currentThread.optString("id");
            String computer = currentState.optString("computer");
            boolean switched = !chat.equals(displayedChat) || !computer.equals(displayedComputer);
            if (switched) {
                if (!lastViewedChat.equals(chat)) {
                    previousViewedChat = lastViewedChat;
                    lastViewedChat = chat;
                }
                chatAdapter.clearRichCache();
            } else if (chatAdapter.unchangedOrPatched(transcript)) {
                restoreReadingPosition(prepared);
                return;
            }
            if (!switched) preserveReadingBeforeReplacement(prepared.thread());
            scroll.contentWillChange();
            displayedChat = chat;
            displayedComputer = computer;
            chatAdapter.replace(transcript);
            updateJumpRail();
            if (switched) scroll.showLatest();
            restoreReadingPosition(prepared);
        } finally {
            Diagnostics.recordPhase("render.apply_rows", SystemClock.elapsedRealtime() - applyStarted);
        }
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
        cancelNavigation();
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

    private void jumpToMatch(TranscriptSearch.Hit match) {
        if (api == null || !displayedComputer.equals(api.fingerprint) || !displayedChat.equals(selectedThreadId)) return;
        int position = match.locate(chatAdapter.rows);
        if (position < 0) {
            transcriptSearch.rowsChanged();
            return;
        }
        cancelNavigation();
        dismissRailPreview();
        scroll.showPosition(position, 0);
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
        List<String> keys = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        int first = scroll.getFirstVisiblePosition(), active = 0;
        for (int i = 0; i < chatAdapter.getCount(); i++) {
            ChatRows.Row row = chatAdapter.getItem(i);
            if ("user".equals(row.type)) {
                if (i <= first) active = keys.size();
                keys.add(row.key);
                labels.add(keys.size() + ". " + ChatRows.navigationText(row.data));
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
            jumpTo(keys.get(position));
            drawer.dismiss();
        });
        Window window = drawer.getWindow();
        if (window != null) {
            window.setBackgroundDrawableResource(android.R.color.transparent);
            window.setGravity(Gravity.RIGHT);
            window.setLayout((int) (getResources().getDisplayMetrics().widthPixels * .86), -1);
        }
        drawer.show();
        list.setSelection(active);
    }

    private final class ChatAdapter extends android.widget.BaseAdapter {
        private final Set<String> expandedPlans=new HashSet<>();
        private int patches;
        boolean unchangedOrPatched(List<ChatRows.Row> next){
            if(next.size()!=rows.size())return false;
            List<Integer> changed=null;
            for(int i=0;i<rows.size();i++){
                ChatRows.Row a=rows.get(i),b=next.get(i);
                if (a == b) continue;
                if(!a.key.equals(b.key)||!a.type.equals(b.type))return false;
                if(a.signature.equals(b.signature))continue;
                if(!"message".equals(b.type)&&!"plan".equals(b.type))return false;
                if(!a.data.optBoolean("streaming")&&!b.data.optBoolean("streaming"))return false;
                View v=scroll.getChildAt(i-scroll.getFirstVisiblePosition());
                if(v!=null&&(!(v.getTag() instanceof Binding binding)||!binding.key.equals(b.key)
                    ||!binding.files.equals(fileSignature(b.data))||!binding.delivery.equals(b.data.optString("delivery"))
                    ||MessageBody.findRich(v)==null))return false;
                if (changed == null) changed = new ArrayList<>();
                changed.add(i);
            }
            if (changed == null) return true;
            rows=next;
            transcriptSearch.rowsChanged();
            for(int i:changed){
                View v=scroll.getChildAt(i-scroll.getFirstVisiblePosition());
                if(v!=null)getView(i,v,scroll);
            }
            if(++patches%50==1)Diagnostics.recordEvent("render.stream.patch");
            return true;
        }
        private final class Binding {
            final String key, bindingState, files, delivery, choiceKey;
            final ChatRows.Signature signature;
            final int expectedVisuals;
            final boolean expectsRichText;

            Binding(ChatRows.Row row, String bindingState, View wrapper) {
                this.key = row.key;
                this.signature = row.signature;
                this.bindingState = bindingState;
                this.files = fileSignature(row.data);
                this.delivery = row.data.optString("delivery");
                this.choiceKey = row.data.optString("choiceKey");
                expectedVisuals = ChatRows.visualCount(row.data);
                // Even plain text can still be hosted by the streaming WebView.
                expectsRichText = "message".equals(row.type) && MessageBody.findRich(wrapper) != null;
            }

            boolean hasPreviews(View wrapper) {
                // ListView may ask for the same row in a second wrapper during measurement.
                // Moving the cached WebView leaves the first wrapper's old signature intact.
                if (expectsRichText && MessageBody.findRich(wrapper) == null) return false;
                return expectedVisuals == 0 || VisualWidgetView.count(wrapper) == expectedVisuals;
            }
        }

        private String fileSignature(JSONObject data) {
            return String.valueOf(data.optJSONArray("files")) + ":" + data.optJSONArray("linkFiles");
        }

        private List<ChatRows.Row> rows = Collections.emptyList();
        private List<ChatRows.Row> allRows = Collections.emptyList();

        private View processToggle(ChatRows.Row row, int position) {
            boolean footer = "processEnd".equals(row.type);
            int headerPosition = footer ? position - row.data.optInt("count") - 1 : position;
            ChatRows.Row header = getItem(headerPosition);
            boolean open = ProcessRows.expanded(header, processChoices);
            int failed = header.data.optInt("failed");
            String label = (header.data.optBoolean("thinking") ? "思考与操作" : "操作记录")
                + " · " + header.data.optInt("tools") + " 次工具调用";
            if (failed > 0) label += " · " + failed + " 次失败";
            LinearLayout line = new LinearLayout(MainActivity.this);
            line.setMinimumHeight(ui.dp(42));
            line.setGravity(Gravity.CENTER_VERTICAL);
            line.setPadding(ui.dp(8), 0, ui.dp(8), 0);
            line.setBackground(ui.pressable(ui.rounded(Color.TRANSPARENT, 10), 10, false));
            TextView title = ui.text(footer ? "收起操作记录" : label, 13, ui.muted);
            title.setTextIsSelectable(false);
            line.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
            ImageView arrow = new ImageView(MainActivity.this);
            arrow.setImageDrawable(new UiIcon("chevron", ui.muted));
            arrow.setRotation(footer ? -90 : open ? 90 : 0);
            line.addView(arrow, new LinearLayout.LayoutParams(ui.dp(16), ui.dp(16)));
            line.setContentDescription((open ? "收起" : "展开") + label);
            line.setOnClickListener(v -> {
                int index = scroll.getPositionForView(v);
                if (index < 0 || index >= rows.size() || !row.key.equals(getItem(index).key)) return;
                int target = footer ? index - row.data.optInt("count") - 1 : index;
                int offset = footer ? 0 : ((View) v.getParent()).getTop() - scroll.getPaddingTop();
                processChoices.put(header.key, !open);
                replace(ProcessRows.visible(allRows, processChoices));
                updateJumpRail();
                scroll.showPosition(target, offset);
            });
            return line;
        }
        private final Map<String, Long> ids = new HashMap<>();
        private final RichTextHints richHints = new RichTextHints();
        private final Map<String, RichMessageView> richCache = PreviewWebView.cache(24);
        private final Map<String, VisualWidgetView> visualCache = PreviewWebView.cache(16);
        private long nextId;

        void clearRichCache() {
            expandedPlans.clear();
            ids.clear();
            richCache.clear();
            visualCache.clear();
        }

        private void recyclePreview(PreviewWebView view) {
            if (view instanceof RichMessageView rich && richCache.containsValue(rich)) {
                rich.onMessageTap(null);
            } else if (!(view instanceof VisualWidgetView) || !visualCache.containsValue(view)) {
                view.dispose();
                return;
            }
            if (view.getParent() instanceof ViewGroup parent) parent.removeView(view);
        }

        void replace(List<ChatRows.Row> value) {
            rows = value;
            transcriptSearch.rowsChanged();
            notifyDataSetChanged();
        }

        @Override public int getCount() { return rows.size(); }
        @Override public ChatRows.Row getItem(int position) {
            int safe = safeListPosition(position, rows.size());
            return safe < 0 ? null : rows.get(safe);
        }
        @Override public long getItemId(int position) {
            ChatRows.Row row = getItem(position);
            if (row == null) return -1;
            String key = row.key;
            Long id = ids.get(key);
            if (id == null) {
                id = ++nextId;
                ids.put(key, id);
            }
            return id;
        }
        @Override public boolean hasStableIds() { return true; }
        @Override public boolean areAllItemsEnabled() { return false; }
        @Override public boolean isEnabled(int position) {
            ChatRows.Row row = getItem(position);
            return row != null && "question".equals(row.type);
        }
        @Override public int getViewTypeCount() { return 2; }
        @Override public int getItemViewType(int position) {
            ChatRows.Row row = getItem(position);
            return row != null && "question".equals(row.type) ? 1 : 0;
        }

        @Override public View getView(int position, View recycled, ViewGroup parent) {
            ChatRows.Row row = getItem(position);
            if (row == null) return recycled != null ? recycled : ui.vertical();
            LinearLayout wrapper = recycled instanceof LinearLayout ? (LinearLayout) recycled : ui.vertical();
            String bound = expandedTools.contains(row.key) + ":" + (api != null ? api.fingerprint : "");
            if ("process".equals(row.type)) bound += ":" + ProcessRows.expanded(row, processChoices);
            Binding previous = wrapper.getTag() instanceof Binding ? (Binding) wrapper.getTag() : null;
            if (previous != null && row.key.equals(previous.key) && !previous.hasPreviews(wrapper)) {
                previous = null;
            }
            if (previous != null && row.key.equals(previous.key) && bound.equals(previous.bindingState)
                && row.signature.equals(previous.signature)) return wrapper;
            if(previous!=null&&row.key.equals(previous.key)&&"plan".equals(row.type)
                &&wrapper.getChildAt(0) instanceof PlanCard card){
                card.update(row.data.optString("text"),row.data.optBoolean("streaming"));
                wrapper.setTag(new Binding(row, bound, wrapper));
                return wrapper;
            }

            if ("summaries".equals(row.type) && previous != null && row.key.equals(previous.key)
                && previous.choiceKey.equals(row.data.optString("choiceKey"))
                && wrapper.getChildAt(0) instanceof InlineSummaryView) {
                ((InlineSummaryView) wrapper.getChildAt(0)).bind(row.data, summaryChoices.get(row.data.optString("choiceKey", row.key)), row.key);
                wrapper.setTag(new Binding(row, bound, wrapper));
                return wrapper;
            }

            if (previous != null
                && "message".equals(row.type)
                && row.key.equals(previous.key)
                && !row.data.optString("text").isEmpty()
                && previous.files.equals(fileSignature(row.data))
                && previous.delivery.equals(row.data.optString("delivery"))
                && MessageBody.update(wrapper, row.data.optString("text"), row.data.optBoolean("streaming"))) {
                wrapper.setTag(new Binding(row, bound, wrapper));
                return wrapper;
            }

            PreviewWebView.visit(wrapper, this::recyclePreview);
            wrapper.removeAllViews();
            wrapper.setPadding(0, 0, 0, ui.dp(6));

            if ("process".equals(row.type) || "processEnd".equals(row.type)) {
                wrapper.setPadding(0, 0, 0, 0);
                wrapper.addView(processToggle(row, position));
            } else if ("tool".equals(row.type)) {
                wrapper.setPadding(0, 0, 0, 0);
                wrapper.addView(toolCard(row.data, row.key));
            } else if ("modelChange".equals(row.type)) {
                wrapper.addView(modelChangeRow(row.data));
            } else if ("contextCompaction".equals(row.type)) {
                TextView compacted = ui.text("上下文已自动压缩", 13, ui.muted);
                UiIcon compact = new UiIcon("compact", ui.muted);
                compact.setBounds(0, 0, ui.dp(16), ui.dp(16));
                compacted.setCompoundDrawablesRelative(compact, null, null, null);
                compacted.setCompoundDrawablePadding(ui.dp(9));
                compacted.setTextIsSelectable(false);
                compacted.setPadding(ui.dp(8), ui.dp(7), 0, ui.dp(7));
                wrapper.addView(compacted);
            } else if ("plan".equals(row.type)) {
                if(row.data.optBoolean("streaming"))Diagnostics.recordEvent("render.stream.plan_create");
                wrapper.addView(new PlanCard(ui,row.data.optString("text"),row.data.optBoolean("streaming"),
                    expandedPlans.contains(row.key),open->{if(open)expandedPlans.add(row.key);else expandedPlans.remove(row.key);}));
            } else if ("user".equals(row.type) || "message".equals(row.type)) {
                boolean isUser = "user".equals(row.type);
                String bodyText = isUser
                    ? (row.data.optString("text").isEmpty() ? "" : ChatRows.userText(row.data.optString("text")))
                    : row.data.optString("text");
                wrapper.addView(bubble(isUser ? "" : row.key, bodyText, isUser, row.data));
            } else if ("summaries".equals(row.type)) {
                String key = row.key;
                InlineSummaryView summary = new InlineSummaryView(ui, revealed, open -> {
                    scroll.keepRowInPlace(wrapper);
                    summaryChoices.put(row.data.optString("choiceKey", key), open);
                });
                summary.bind(row.data, summaryChoices.get(row.data.optString("choiceKey", key)), key);
                wrapper.addView(summary);
            } else if ("activity".equals(row.type)) {
                LinearLayout activity = ui.vertical();
                ActivityStatusView liveStatus = new ActivityStatusView(ui);
                liveStatus.showActivity(row.data.optString("label", "正在思考…"));
                activity.addView(liveStatus);
                wrapper.addView(activity);
            } else if ("transcriptState".equals(row.type)) {
                LinearLayout state = ui.vertical();
                state.setPadding(ui.dp(8), ui.dp(40), ui.dp(8), ui.dp(24));
                ActivityStatusView title = new ActivityStatusView(ui);
                if (row.data.optBoolean("loading")) title.showActivity(row.data.optString("title"));
                else title.setStatusText(row.data.optString("title"));
                state.addView(title);
                String detail = row.data.optString("detail");
                if (!detail.isEmpty()) {
                    TextView text = ui.text(detail, 13, ui.muted);
                    text.setPadding(0, ui.dp(8), 0, 0);
                    state.addView(text);
                }
                wrapper.addView(state);
            } else if ("question".equals(row.type)) {
                wrapper.addView(approvalAndQuestionUi.questionCard(row, currentThread.optString("id")));
            } else if ("approval".equals(row.type)) {
                JSONObject approval = row.data;
                String threadId = displayedChat;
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
                TextView stats=ui.text("本轮用量  ›",12,ui.muted);
                stats.setTextIsSelectable(false);
                stats.setOnClickListener(v->ui.showChatDialog(new AlertDialog.Builder(MainActivity.this).setTitle("本轮用量")
                    .setMessage(row.data.optString("summary")).setPositiveButton("关闭",null)));
                wrapper.addView(stats);
            } else {
                TextView welcome = ui.text("一起把想法变成现实\n发送任务，继续电脑上的工作。", 20, ui.foreground);
                welcome.setPadding(ui.dp(8), ui.dp(90), ui.dp(8), ui.dp(32));
                wrapper.addView(welcome);
            }
            wrapper.setTag(new Binding(row, bound, wrapper));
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

    java.util.function.Consumer<String> quoteTarget() {
        int selection = renderGate.selectionGeneration();
        EditText input = composer;
        TextDrafts owner = drafts;
        String chat = displayedChat;
        return text -> {
            if (input == null || input != composer || owner == null || owner != drafts || chat.isEmpty()
                    || !chat.equals(selectedThreadId) || !renderGate.isCurrent(selection, visible)) return;
            quoteSelection(text);
            input.post(() -> {
                if (input == composer && input.hasFocus() && renderGate.isCurrent(selection, visible))
                    getSystemService(InputMethodManager.class).showSoftInput(input, InputMethodManager.SHOW_IMPLICIT);
            });
        };
    }

    private void quoteSelection(String selected) {
        String quote = MessageBody.quoteBlock(selected);
        if (quote.isEmpty()) return;
        composer.getText().insert(0, quote);
        composer.requestFocus();
        composer.setSelection(composer.length());
    }

    private View bubble(String key, String content, boolean user, JSONObject data) {
        JSONArray files = data.optJSONArray("files");
        String delivery = data.optString("delivery");
        boolean streaming = data.optBoolean("streaming");
        boolean queued = !data.optString("queuedId").isEmpty();
        LinearLayout card = ui.vertical();
        card.setPadding(ui.dp(14), ui.dp(8), ui.dp(14), ui.dp(10));
        card.setBackground(
            user
                ? ui.rounded(ui.surface(43, 43, 43), 20)
                : (ui.palette.dark ? ui.rounded(ui.surface(27, 27, 27), 20) : ui.cardSurface(27, 27, 27, 20))
        );
        if (!content.isEmpty()) {
            if (user) {
                TextView message = ui.text(content, 16, ui.foreground);
                MessageBody.enableQuote(message);
                card.addView(message);
            }
            else {
                RichMessageView reusable = key.isEmpty() || chatAdapter == null ? null : chatAdapter.richCache.get(key);
                RichTextHints.Hint hint = streaming || reusable != null || chatAdapter == null ? null
                    : chatAdapter.richHints.lookup(displayedComputer, key, content);
                RichMessageView created = MessageBody.add(this, card, content, ui.foreground, ui.muted, streaming, reusable, hint);
                if (!key.isEmpty() && revealed.put("reply:" + key, 1) != null && reusable == null && created != null) {
                    created.restoreFirstRender();
                }
                if (created != null) created.bindFiles(currentThread.optString("id"), ChatRows.linkFiles(data));
                if (created != null && !key.isEmpty() && chatAdapter != null && chatAdapter.richCache.get(key) != created) {
                    chatAdapter.richCache.put(key, created);
                }
            }
            if (card.getChildCount() > 0) messageActions.bind(card, card.getChildAt(0), content, scroll, user ? data : null);
        }
        chatFiles.add(card, key, files, currentThread.optString("id"), api, chatAdapter == null ? null : chatAdapter.visualCache);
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

    private View modelChangeRow(JSONObject data) {
        android.widget.FrameLayout row=new android.widget.FrameLayout(this);
        row.setPadding(0,ui.dp(8),0,ui.dp(8));
        View line=new View(this);
        line.setBackgroundColor(palette.dark?0xff47484b:0xffdedfe2);
        row.addView(line,new android.widget.FrameLayout.LayoutParams(-1,Math.max(1,ui.dp(1)),Gravity.CENTER));
        TextView text=ui.text("模型已从 "+data.optString("from")+" 更改为 "+data.optString("to")+"。",12,ui.muted);
        text.setGravity(Gravity.CENTER);
        text.setPadding(ui.dp(6),0,ui.dp(6),0);
        UiIcon cube=new UiIcon("cube",ui.muted), info=new UiIcon("info",ui.muted);
        for (UiIcon icon:new UiIcon[]{cube,info}) icon.setBounds(0,0,ui.dp(15),ui.dp(15));
        text.setCompoundDrawablesRelative(cube,null,info,null);
        text.setCompoundDrawablePadding(ui.dp(5));
        text.setBackgroundColor(ui.background);
        android.widget.FrameLayout.LayoutParams position=new android.widget.FrameLayout.LayoutParams(-2,-2,Gravity.CENTER);
        position.setMargins(ui.dp(12),0,ui.dp(12),0);
        row.addView(text,position);
        return row;
    }

    private View noticeCard(JSONObject data) {
        LinearLayout card = new LinearLayout(this);
        card.setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(12));
        GradientDrawable shape=ui.rounded(palette.dark?0xff202124:Color.WHITE,12);
        shape.setStroke(Math.max(1,ui.dp(1)),palette.dark?0xff494a4d:0xffdedfe2);
        card.setBackground(shape);
        View icon=new View(this);
        icon.setBackground(new UiIcon(data.optBoolean("error")?"alert":"info",ui.foreground));
        card.addView(icon,new LinearLayout.LayoutParams(ui.dp(18),ui.dp(18)));
        String detail=data.optString("detail");
        if(detail.isEmpty())detail=data.optString("title","任务已中断");
        android.text.SpannableString styled=new android.text.SpannableString(detail);
        java.util.regex.Matcher urls=java.util.regex.Pattern.compile("https?://[^\\s]+").matcher(detail);
        while(urls.find())styled.setSpan(new android.text.style.ForegroundColorSpan(palette.dark?0xff83b6ff:0xff1667cf),
            urls.start(),urls.end(),android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        TextView body=ui.text("",14,ui.foreground);
        body.setText(styled);
        body.setTextIsSelectable(true);
        body.setPadding(ui.dp(10),0,0,0);
        card.addView(body,new LinearLayout.LayoutParams(0,-2,1));

        LinearLayout wrapper = ui.vertical();
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.setMargins(0, ui.dp(6), ui.dp(12), ui.dp(6));
        wrapper.addView(card, params);
        return wrapper;
    }

    private void beginVoiceInput() {
        if (composer == null || MobileState.hasDraftText(composer.getText()) || isSending()) return;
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
            || MobileState.hasDraftText(composer.getText())) {
            return;
        }
        final String chat = voiceChat;
        final String computer = voiceComputer;
        cancelVoice();
        if (speechInput == null) speechInput = new SpeechInput(this);
        speechInput.start(new SpeechInput.Listener() {
            @Override public void text(String value) {
                if (isDestroyed() || api == null || !computer.equals(api.fingerprint)) return;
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
        beginPolling(refresh, false);
    }

    private void beginPolling(boolean refresh, boolean resume) {
        if (api == null) return;
        try {
            Intent intent = new Intent(this, SessionService.class);
            if (refresh) intent.setAction("refresh");
            else if (resume) intent.setAction(SessionService.ACTION_FOREGROUND).putExtra("reopened", firstForeground);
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

    private void openConversation(String computer, String id, boolean approval) {
        JSONObject latest = SessionService.latest;
        if (api == null || !computer.equals(api.fingerprint) || !ChatCatalog.contains(currentState, computer, id)
                || latest != null && !ChatCatalog.contains(latest, computer, id) || SessionService.archives.hides(computer, id)) {
            ui.toast("会话已不可用，请刷新列表");
            return;
        }
        chatChoice++;
        selectDraft(id);
        prepareReading(computer);
        if (approval) navigation.reviewApproval();
        try { render(currentState); }
        catch (Exception error) { ui.toast("正在重新同步会话"); }
        beginPolling();
        if (conversationDrawer != null) conversationDrawer.dismiss();
    }

    private void returnToPrevious() {
        if (currentState == null || api == null || previousViewedChat.isEmpty()) {
            ui.toast("暂无上一会话");
            return;
        }
        openConversation(api.fingerprint, previousViewedChat, false);
    }

    private void chooseChat() {
        if (conversationDrawer != null && conversationDrawer.isShowing()) {conversationDrawer.dismiss();return;}
        if (currentState == null) {
            ui.toast("尚无聊天列表，请先连接电脑");
            return;
        }
        refreshCatalogNow();
        try {
            List<JSONObject> rows = ChatCatalog.buildRows(currentState, getSharedPreferences("dismissedQuestions", MODE_PRIVATE)
                .getStringSet("keys", Collections.emptySet()));
            Dialog drawer = split.overlay();
            TextView archiving = ui.text("", 13, ui.accent);
            archiving.setTextIsSelectable(false);
            archiving.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            LinearLayout panel = ui.panel(drawer, "会话", drawer::dismiss, archiving);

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

            String computer = api == null ? "" : api.fingerprint;
            java.util.function.Consumer<String> create = base -> {
                JSONObject latest = SessionService.latest;
                if (!drawer.isShowing() || !visible || api == null || !computer.equals(api.fingerprint)
                        || latest == null || !computer.equals(latest.optString("computer"))
                        || !latest.optBoolean("online")) {
                    ui.toast("请先连接原来的电脑");
                    return;
                }
                if (!WorkspaceCatalog.permits(latest, base)) {
                    ui.toast("工作区已不可用，请刷新会话列表");
                    refreshCatalogNow();
                    return;
                }
                drawer.dismiss();
                createProjectChat(base);
            };
            WorkspacePicker picker = new WorkspacePicker(this, ui, workspaceCatalog, currentState, create,
                (rootId, name) -> {
                    if (drawer.isShowing() && visible) createWorkspace(computer, rootId, name);
                });
            picker.setCreatingWorkspace(creatingWorkspace);
            LinearLayout tabs = new LinearLayout(this);
            tabs.setGravity(Gravity.CENTER_VERTICAL);
            panel.addView(tabs, panel.indexOfChild(searchBar));
            LinearLayout workspace = ui.vertical();
            workspace.addView(picker);
            panel.addView(workspace, panel.indexOfChild(searchBar));
            ChatFolders folders = new ChatFolders(
                this,
                sidebarStatus,
                rows,
                picker,
                archiving,
                worker, () -> visible && currentState != null && currentState.optBoolean("online") ? api : null,
                computer,
                selectedThreadId,
                (id, approval) -> openConversation(computer, id, approval),
                create,
                this::showChatActions
            );
            LinearLayout overviewBar = folders.overviewBar(ui, this::refreshCatalogNow);
            panel.addView(overviewBar, panel.indexOfChild(searchBar));
            panel.addView(folders, new LinearLayout.LayoutParams(-1, 0, 1));
            TextView conversations = ui.text("会话列表", 14, ui.foreground);
            TextView overview = ui.text("任务总览", 14, ui.foreground);
            TextView[] sections = {conversations, overview};
            View.OnClickListener select = selected -> {
                for (TextView tab : sections) {
                    boolean active = tab == selected;
                    tab.setSelected(active);
                    tab.setTextColor(active ? ui.accent : ui.muted);
                    tab.setBackground(ui.pressable(ui.rounded(active ? ui.surface(39, 39, 39) : Color.TRANSPARENT, 8), 8, false));
                }
                workspace.setVisibility(selected == overview ? View.GONE : View.VISIBLE);
                overviewBar.setVisibility(selected == overview ? View.VISIBLE : View.GONE);
                search.setHint(selected == overview ? "搜索任务或工作区" : "搜索会话");
                folders.showOverview(selected == overview);
            };
            for (TextView tab : sections) {
                tab.setTextIsSelectable(false);
                tab.setGravity(Gravity.CENTER);
                tab.setOnClickListener(select);
                tabs.addView(tab, new LinearLayout.LayoutParams(0, ui.dp(44), 1));
            }
            select.onClick(conversations);
            if (!previousViewedChat.isEmpty()) {
                Button previous = ui.icon("back", "返回上一会话", false);
                previous.setOnClickListener(v -> returnToPrevious());
                tabs.addView(previous, new LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)));
            }

            search.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int a, int c, int f) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                    clearSearch.setVisibility(s.length() > 0 ? View.VISIBLE : View.GONE);
                    folders.query(s.toString());
                }
                @Override public void afterTextChanged(Editable e) {}
            });

            Button reloadAll = ui.secondaryButton("重新加载全部会话");
            reloadAll.setOnClickListener(v -> reloadChats(computer, ""));
            panel.addView(reloadAll, new LinearLayout.LayoutParams(-1, ui.dp(44)));

            LinearLayout drawerFooter = new LinearLayout(this);
            drawerFooter.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams footerParams = new LinearLayout.LayoutParams(-1, -2);
            footerParams.topMargin = ui.dp(8);

            Button promptsBtn = ui.secondaryButton("提示词管理");
            LinearLayout.LayoutParams promptsBtnParams = new LinearLayout.LayoutParams(0, ui.dp(44), 1);
            promptsBtn.setLayoutParams(promptsBtnParams);
            promptsBtn.setOnClickListener(v -> {
                drawer.dismiss();
                promptManager.open();
            });
            drawerFooter.addView(promptsBtn);

            Button settingsBtn = ui.secondaryButton("设置");
            LinearLayout.LayoutParams settingsBtnParams = new LinearLayout.LayoutParams(0, ui.dp(44), 1);
            settingsBtnParams.leftMargin = ui.dp(8);
            settingsBtn.setLayoutParams(settingsBtnParams);
            settingsBtn.setOnClickListener(v -> {
                drawer.dismiss();
                settingsDialogs.openSettings();
            });
            drawerFooter.addView(settingsBtn);
            panel.addView(drawerFooter, footerParams);
            int drawerWidth = Math.min(getResources().getDisplayMetrics().widthPixels - ui.dp(52), ui.dp(380));
            drawer.setCanceledOnTouchOutside(true);
            Window drawerWindow = drawer.getWindow();
            if (drawerWindow != null) {
                drawerWindow.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
                drawerWindow.setDimAmount(.36f);
                drawerWindow.setLayout(drawerWidth, -1);
                drawerWindow.setGravity(Gravity.START);
            }
            conversationDrawer = drawer;
            activeWorkspacePicker = picker;
            drawer.setOnDismissListener(d -> {
                if (conversationDrawer == drawer) {
                    conversationDrawer = null;
                    activeWorkspacePicker = null;
                }
            });
            drawer.show();
        } catch (Exception error) {
            ui.toast("聊天列表读取失败");
        }
    }

    private void createWorkspace(String computer, String rootId, String name) {
        if (creatingWorkspace) return;
        RemoteApi original = api;
        if (original == null || !computer.equals(original.fingerprint)
                || !WorkspaceCatalog.permitsWorkspace(SessionService.latest, computer, rootId)) {
            ui.toast("工作区授权已变化，请刷新列表");
            refreshCatalogNow();
            return;
        }
        creatingWorkspace = true;
        if (activeWorkspacePicker != null) activeWorkspacePicker.setCreatingWorkspace(true);
        String operation = UUID.randomUUID().toString();
        submissions.execute(() -> {
            RemoteApi channel = original.readChannel();
            String result;
            try {
                if (!WorkspaceCatalog.permitsWorkspace(SessionService.latest, computer, rootId))
                    throw new RemoteApi.ApiException(403, "工作区授权已变化");
                JSONObject receipt = channel.createWorkspace(rootId, name, operation);
                result = WorkspaceCatalog.creationResult(receipt);
            } catch (RemoteApi.ApiException error) {
                result = ui.error(error);
            } catch (Exception uncertain) {
                result = WorkspaceCatalog.creationResult(null);
            } finally {
                channel.cancel();
            }
            String message = result;
            runOnUiThread(() -> {
                creatingWorkspace = false;
                if (isDestroyed()) return;
                if (activeWorkspacePicker != null) activeWorkspacePicker.setCreatingWorkspace(false);
                if (api != original) return;
                refreshCatalogNow();
                if (visible && !isFinishing()) ui.showChatDialog(new AlertDialog.Builder(this)
                    .setTitle("新建工作区").setMessage(message).setPositiveButton("知道了", null));
            });
        });
    }

    private void createProjectChat(String base) {
        if (creationChoice >= 0) {
            ui.toast("正在创建新会话…");
            return;
        }
        if (api == null || currentState == null || !currentState.optBoolean("online")) {
            ui.toast("请先连接电脑");
            return;
        }
        creationChoice = chatChoice;
        creationAcknowledged = false;
        String previousChat = selectedThreadId;
        boolean hadAttachments = attachments.hasFiles();
        setButtons(false);
        Diagnostics.recordState("chat_create", "started");
        RemoteApi original = api;
        String operation = UUID.randomUUID().toString();
        submissions.execute(() -> {
            long requestStarted = SystemClock.elapsedRealtime();
            RemoteApi channel = null;
            try {
                channel = original.readChannel();
                JSONObject target = base.startsWith("project:") ? new JSONObject().put("workspaceId", base.substring(8))
                    : new JSONObject().put("baseThreadId", base);
                JSONObject response = channel.submitWithReceipt("/v1/threads/new", target, operation, () -> {
                    Diagnostics.recordState("chat_create", "pending");
                    runOnUiThread(() -> {
                        if (api != original || isDestroyed() || creationChoice != chatChoice) return;
                        creationAcknowledged = true;
                        setButtons(currentThread != null && currentThread.optBoolean("ready"));
                    });
                });
                Diagnostics.recordState("chat_create", "confirmed");
                runOnUiThread(() -> {
                    long applyStarted = SystemClock.elapsedRealtime();
                    try {
                        if (api != original || isDestroyed()) return;
                        if (creationChoice != chatChoice || !previousChat.equals(selectedThreadId) || !visible
                                || (!hadAttachments && attachments.hasFiles())) {
                            if (visible) ui.toast("新会话已创建，可在侧栏查看");
                            checkSelectionAfterCreate();
                            return;
                        }
                        selectDraft(response.optString("id"));
                        openingChat = selectedThreadId;
                        String createdName = response.optString("name", "新聊天");
                        try {
                            startForegroundService(
                                new Intent(this, SessionService.class)
                                    .setAction(SessionService.ACTION_THREAD_CREATED)
                                    .putExtra("createdThreadId", selectedThreadId)
                                    .putExtra("name", createdName)
                                    .putExtra("baseThreadId", base)
                            );
                        } catch (Exception unavailable) { beginPolling(true); }
                        try {
                            render(MobileState.addCreatedThread(currentState, selectedThreadId, createdName, base));
                        } catch (Exception ignored) {}
                        Diagnostics.recordState("chat_create", "selected");
                    } finally {
                        Diagnostics.recordPhase("chat.create.apply", SystemClock.elapsedRealtime() - applyStarted);
                    }
                });
            } catch (Exception e) {
                boolean rejected = e instanceof RemoteApi.ApiException || e instanceof RemoteApi.NotSent;
                Diagnostics.recordState("chat_create", rejected ? "failed" : "unconfirmed");
                runOnUiThread(() -> {
                    if (api == original && !isDestroyed()) {
                        if (!rejected) checkSelectionAfterCreate();
                        else refreshCatalogNow();
                        if (!visible) return;
                        if (e instanceof RemoteApi.NotSent) ui.toast("新建请求未发出，请检查连接");
                        else ui.toast((rejected ? "电脑拒绝新建会话：" : "创建结果待核对：") + ui.error(e));
                    }
                });
            } finally {
                if (channel != null) channel.cancel();
                Diagnostics.recordPhase("chat.create.request", SystemClock.elapsedRealtime() - requestStarted);
                runOnUiThread(() -> {
                    creationChoice = -1;
                    if (!isDestroyed()) setButtons(currentThread != null && currentThread.optBoolean("ready"));
                });
            }
        });
    }

    private void checkSelectionAfterCreate() {
        // A late create can change the gateway's selection after the user has moved on.
        pendingSelectionCheck = !visible;
        if (!visible || api == null) return;
        try {
            startForegroundService(new Intent(this, SessionService.class)
                .setAction(SessionService.ACTION_RECHECK_SELECTION)
                .putExtra("threadId", selectedThreadId));
        } catch (Exception unavailable) { refreshCatalogNow(); }
    }

    private void reloadChats(String computer, String target) {
        if (api == null || !computer.equals(api.fingerprint)
                || !target.isEmpty() && SessionService.archives.hides(computer, target)) {
            ui.toast("会话已变化，请重新打开会话列表");
            return;
        }
        ui.toast(SessionService.reloadChats(api, target));
    }

    private void showChatActions(JSONObject row, View anchor) {
        LinearLayout panel = ui.vertical();
        panel.setPadding(ui.dp(6), ui.dp(6), ui.dp(6), ui.dp(6));
        panel.setBackground(ui.cardSurface(43, 43, 43, 18));
        panel.setClipToOutline(true);
        PopupWindow[] popup = {null};
        boolean pinned = row.optBoolean("pinned");
        String computer = api == null ? "" : api.fingerprint;
        String id = row.optString("id");

        if (!id.isEmpty()) addChatMenuItem(panel, popup, "重新加载此会话", ui.foreground, () -> reloadChats(computer, id));
        addChatMenuItem(panel, popup, "重命名", ui.foreground, () -> renameChatDialog(row));
        addChatMenuItem(panel, popup, pinned ? "取消置顶" : "置顶", ui.foreground, () -> pinChat(row, !pinned));
        addChatMenuItem(panel, popup, "导出 Markdown", ui.foreground, () -> exportChat(row));
        addChatMenuItem(panel, popup, "归档", ui.foreground, () -> confirmArchiveChat(row));
        addChatMenuItem(panel, popup, "删除", palette.dark ? 0xffff8a80 : 0xffc62828, () -> confirmDeleteChat(row));

        ScrollView menu = new ScrollView(this);
        menu.setBackground(ui.cardSurface(43, 43, 43, 18));
        menu.setClipToOutline(true);
        menu.addView(panel);
        popup[0] = AnchoredMenu.show(this, anchor, menu, ui.dp(196), false);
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

        ui.showChatDialog(new AlertDialog.Builder(this)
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
            }));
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
        String computer = api == null ? "" : api.fingerprint;
        ui.showChatDialog(new AlertDialog.Builder(this)
            .setTitle("归档会话")
            .setMessage("将“" + title + "”归档？\n归档后可在电脑 Codex 的已归档列表中查看。")
            .setNegativeButton("取消", null)
            .setPositiveButton("归档", (dialog, which) -> {
                if (api == null || !computer.equals(api.fingerprint) || currentState == null || !currentState.optBoolean("online")) {
                    ui.toast("请先连接电脑");
                    return;
                }
                try {
                    startForegroundService(new Intent(this, SessionService.class)
                        .setAction(SessionService.ACTION_ARCHIVE)
                        .putExtra("computer", computer).putExtra("archiveId", id));
                } catch (Exception e) {
                    ui.toast(ui.error(e));
                }
            }));
    }

    private void confirmDeleteChat(JSONObject row) {
        String id = row.optString("id");
        String title = row.optString("name", "该会话");
        ui.showChatDialog(new AlertDialog.Builder(this)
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
            }));
    }

    private void handleThreadRemoved(String id) {
        if (drafts != null) drafts.remove(id);
        if (api != null) readingPositions.forget(api.fingerprint, id);
        if (id.equals(displayedChat)) {
            displayedChat = "";
            cancelNavigation();
        }
        if (id.equals(selectedThreadId)) {
            JSONArray catalog = currentState == null ? null : currentState.optJSONArray("catalog");
            JSONArray fallback = catalog != null && catalog.length() > 0
                ? catalog
                : (currentState == null ? null : currentState.optJSONArray("threads"));
            selectDraft(MobileState.replacementSelection(fallback, id));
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
            ui.showChatDialog(new AlertDialog.Builder(this)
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
                    exportMarkdown(filename, markdown, which == 0 ? null : title);
                })
                .setNegativeButton("关闭", null));
        } catch (Exception e) {
            ui.toast(ui.error(e));
        }
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (attachments != null && attachments.permissionResult(request, results)) return;
        if (request == 207) {
            if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) openVoiceInput();
            else if (!shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) microphoneSettings();
            else ui.toast("未开启麦克风权限，可继续键盘输入，长按可重试");
            return;
        }
        if (request == 201) connection.prepareEasyTier();
    }

    void downloadPlan(String body) {
        exportMarkdown("计划.md", body, null);
    }

    private void exportMarkdown(String filename, String markdown, String shareTitle) {
        worker.execute(() -> {
            try {
                if (shareTitle == null) {
                    byte[] bytes = markdown.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    runOnUiThread(chatFiles.prepareGeneratedSave(filename, bytes, "text/markdown"));
                    return;
                }
                File exported = chatFiles.writeExport(filename, markdown);
                runOnUiThread(() -> {
                    if (!isDestroyed() && !isFinishing()) chatFiles.shareFile(exported, shareTitle);
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    if (!isDestroyed() && !isFinishing()) ui.toast(ui.error(e));
                });
            }
        });
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == REQUEST_EXPORT_DIAGNOSTICS) {
            if (result == RESULT_OK && data != null && data.getData() != null) {
                Diagnostics.export(this, data.getData(), success ->
                    ui.toast(success ? "诊断日志已导出" : "诊断日志导出失败")
                );
            }
            return;
        }
        if (attachments != null && attachments.result(request, result, data)) return;
        if (chatFiles.saveResult(request, result, data)) return;
        if (appUpdates != null && appUpdates.activityResult(request)) return;
        if (connection.handleActivityResult(request, result, data)) return;
        if (request == 206) {
            String mode = pendingVpnMode;
            pendingVpnMode = "";
            networkRestoreAttempted = true;
            if (result == RESULT_OK && NetworkSettings.canRestore(this, mode)) {
                startSavedVpnRestore(mode);
                beginPolling(true);
            }
            else if (result != RESULT_OK) {
                NetworkSettings.pauseVpn(this, mode);
                ui.toast("VPN 未授权，可在连接设置中重新连接");
            }
        }
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        reloadNetworkConnection();
        if (Intent.ACTION_MAIN.equals(intent.getAction()) && intent.hasCategory(Intent.CATEGORY_LAUNCHER)) {
            if (visible) restoreSavedNetwork();
            showLaunchAnimation();
            appUpdates.launch();
        }
        connection.refreshPairingUi();
        String id = intent.getStringExtra("threadId");
        if (id != null && !id.isEmpty() && !id.equals(selectedThreadId)) {
            chatChoice++;
            selectDraft(id);
        }
        if (api != null && visible) beginPolling();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        attachments.saveCameraState(out);
        out.putString("previewPickerId", chatFiles.pickerId());
        out.putString("pendingVpnMode", pendingVpnMode);
        out.putBoolean("connectionGuideVisible", connectionGuideVisible);
        out.putBoolean("pairingInProgress", PairingCoordinator.busy() || connection.hasPairingUi());
        flushDrafts();
        if (api != null) out.putString("selectedComputer", api.fingerprint);
        out.putString("selectedChat", selectedThreadId);
        super.onSaveInstanceState(out);
    }

    private void reloadNetworkConnection() {
        try {
            if (storage.hasUnchangedSnapshot()) return;
            JSONObject saved = storage.load();
            if (saved == null) return;
            if (api == null || (api.fingerprint.equals(saved.optString("fingerprint")) && !ConnectionProfile.matches(saved, api.address, api.fingerprint, api.token))) {
                if (api != null) api.cancel();
                api = new RemoteApi(saved.getString("address"), saved.getString("fingerprint"), saved.getString("token"));
                bindDrafts();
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
        SessionService.foreground = true;
        reloadNetworkConnection();
        if (api != null) {
            try { api = new RemoteApi(api.address, api.fingerprint, api.token); }
            catch (Exception error) { ui.toast(ConnectionFailure.describe(error)); }
            if (!firstForeground && drafts != null) drafts.retry();
        }
        if (appUpdates != null) appUpdates.resume();
        IntentFilter filter = new IntentFilter(SessionService.UPDATE);
        filter.addAction(PairingCoordinator.UPDATE);
        filter.addAction(SessionService.USAGE_UPDATE);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(updates, filter, RECEIVER_NOT_EXPORTED);
        else registerReceiver(updates, filter);
        connection.refreshPairingUi();
        if (api != null) {
            restoreSavedNetwork();
            beginPolling(false, true);
            firstForeground = false;
            if (pendingSelectionCheck) checkSelectionAfterCreate();
        }
        renderHandler.post(themeClock);
        connection.startSmartRoute();
    }

    private float drawerStartX, drawerStartY;
    private boolean drawerTracking;
    @Override public boolean dispatchTouchEvent(android.view.MotionEvent event) {
        int action=event.getActionMasked();
        if(action==android.view.MotionEvent.ACTION_DOWN){
            drawerStartX=event.getX();
            drawerStartY=event.getY();
            drawerTracking=currentState!=null && drawerStartX<ui.dp(48) && composer!=null &&
                drawerStartY<getWindow().getDecorView().getHeight()-ui.dp(112);
        }else if(drawerTracking && action==android.view.MotionEvent.ACTION_MOVE){
            float dx=event.getX()-drawerStartX, dy=Math.abs(event.getY()-drawerStartY);
            if(dy>ui.dp(24)||dx<0-ui.dp(12))drawerTracking=false;
            else if(dx>ui.dp(64)){
                drawerTracking=false;
                android.view.MotionEvent cancel=android.view.MotionEvent.obtain(event);
                cancel.setAction(android.view.MotionEvent.ACTION_CANCEL);
                super.dispatchTouchEvent(cancel);
                cancel.recycle();
                chooseChat();
                return true;
            }
        }else drawerTracking=false;
        if (taskPanel != null) taskPanel.touch(event);
        if (messageActions != null) messageActions.touch(event);
        return super.dispatchTouchEvent(event);
    }

    @Override protected void onPause() {
        messageActions.dismiss();
        cancelVoice();
        flushDrafts();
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
        if (settingsDialogs != null) settingsDialogs.refresh();
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        if (root != null) root.requestFocus();
    }

    @Override protected void onStop() {
        dismissContext();
        if (taskPanel != null) taskPanel.dismissDiff();
        if (chatAdapter != null) chatAdapter.richHints.clear();
        if (transcriptSearch != null) transcriptSearch.close();
        connection.stopSmartRoute();
        cancelVoice();
        renderHandler.removeCallbacks(themeClock);
        if (pendingVpnMode.isEmpty()) networkRestoreAttempted = false;
        visible = false;
        renderGate.invalidate();
        rowHistory = null;
        renderHandler.removeCallbacks(flushRows);
        deferredRows = null;
        listScrolling = false;
        SessionService.foreground = false;
        generation++;
        unregisterReceiver(updates);
        if (api != null) {
            getPreferences(MODE_PRIVATE).edit().putString("selected:" + api.fingerprint, selectedThreadId).apply();
            api.cancel();
        }
        commands.clear();
        for (ModelChange change : modelChanges.values()) {
            change.channel.retireReadChannel();
        }
        modelChanges.clear();
        for (RemoteApi channel : commandChannels.values()) channel.retireReadChannel();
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
        closeDrafts(false);
        resetHistory("");
        historyWorker.shutdownNow();
        if (taskPanel != null) taskPanel.close();
        if (conversationDrawer != null) conversationDrawer.dismiss();
        if (attachments != null) attachments.close();
        PreviewWebView.release(this);
        cancelVoice();
        if (speechInput != null) speechInput.destroy();
        if (voiceModels != null) voiceModels.close();
        if (connection != null) connection.close();
        if (settingsDialogs != null) settingsDialogs.close();
        if (promptManager != null) promptManager.close();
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
        submissions.shutdownNow();
        UiPalette.release(this);
        super.onDestroy();
    }
}
