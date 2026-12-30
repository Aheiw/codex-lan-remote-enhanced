package dev.codexlan.remote;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.json.JSONArray;
import org.json.JSONObject;

/** Virtualized sidebar folders; expansion is remembered independently per computer. */
final class ChatFolders extends ListView {
    private static final int TYPE_HEADER = 0;
    private static final int TYPE_CHAT = 1;

    private final Activity activity;
    private final TextView archiving;
    private final String computer;
    private final Executor worker;
    private final Supplier<RemoteApi> onlineApi;
    private final SidebarStatus statuses;
    private final Map<String, List<JSONObject>> groups = new LinkedHashMap<>();
    private final Map<String, String> expansionKeys = new HashMap<>();
    private RemoteApi statusOwner;
    private RemoteApi statusChannel;
    private List<String> statusBatch;
    private boolean legacyGateway;
    private boolean incompleteStatus;
    private boolean online;
    private TextView overviewSummary;
    private View overviewRefresh;
    private final Runnable refreshStatus = this::readCatalogStatus;
    private String selected;
    private final BiConsumer<String, Boolean> open;
    private boolean overview;
    private final Consumer<String> create;
    private final BiConsumer<JSONObject, View> manage;
    private final UiPalette palette;
    private final SharedPreferences preferences;
    private final float density;
    private final Map<String, UiIcon> iconCache = new HashMap<>();

    private List<JSONObject> rows;
    private final ChatCatalog.Cache catalogCache = new ChatCatalog.Cache();
    private final List<JSONObject> visible = new ArrayList<>();
    private final Map<String, JSONObject> headers = new LinkedHashMap<>();
    private String query = "";
    private final WorkspacePicker picker;
    private final FolderSnapshot snapshot;
    private String animateGroup = "";

    private static final class HeaderHolder {
        JSONObject bound;
        int running;
        final LinearLayout box;
        final GradientDrawable background;
        final ImageView folder;
        final TextView title;
        final TextView count;
        final ImageView arrow;
        final ImageView pin;
        final ImageView add;

        HeaderHolder(LinearLayout box, GradientDrawable background, ImageView folder, TextView title,
                TextView count, ImageView arrow, ImageView pin, ImageView add) {
            this.box = box;
            this.background = background;
            this.folder = folder;
            this.title = title;
            this.count = count;
            this.arrow = arrow;
            this.pin = pin;
            this.add = add;
        }
    }

    private static final class ChatHolder {
        JSONObject bound;
        final LinearLayout box;
        final GradientDrawable background;
        final TextView title;
        final View working;
        final View unread;
        final TextView status;
        final ImageView more;

        ChatHolder(LinearLayout box, GradientDrawable background, TextView title,
                View working, View unread, TextView status, ImageView more) {
            this.box = box;
            this.background = background;
            this.title = title;
            this.working = working;
            this.unread = unread;
            this.status = status;
            this.more = more;
        }
    }

    private final BaseAdapter adapter = new BaseAdapter() {
        @Override public int getCount() { return visible.size(); }
        @Override public JSONObject getItem(int position) { return visible.get(position); }
        @Override public long getItemId(int position) { return position; }
        @Override public int getViewTypeCount() { return 2; }
        @Override public int getItemViewType(int position) {
            return headers.containsKey(getItem(position).optString("id")) ? TYPE_HEADER : TYPE_CHAT;
        }

        @Override public View getView(int position, View reused, ViewGroup parent) {
            JSONObject row = getItem(position);
            if (getItemViewType(position) == TYPE_HEADER) {
                HeaderHolder holder = createOrReuseHeader(reused);
                bindHeader(holder, row);
                return holder.box;
            }
            ChatHolder holder = createOrReuseChat(reused);
            bindChat(holder, row);
            return holder.box;
        }
    };

    private HeaderHolder createOrReuseHeader(View reused) {
        if (reused instanceof LinearLayout && reused.getTag() instanceof HeaderHolder) {
            return (HeaderHolder) reused.getTag();
        }
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setPadding(dp(12), dp(8), dp(10), dp(8));
        box.setMinimumHeight(dp(52));
        GradientDrawable background = new GradientDrawable();
        background.setCornerRadius(dp(14));
        box.setBackground(background);

        ImageView folder = new ImageView(activity);
        box.addView(folder, new LinearLayout.LayoutParams(dp(21), dp(21)));

        LinearLayout labels = new LinearLayout(activity);
        labels.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams space = new LinearLayout.LayoutParams(0, -2, 1);
        space.leftMargin = dp(10);
        space.rightMargin = dp(6);
        box.addView(labels, space);

        TextView title = text("", 14, palette.foreground);
        title.setMaxLines(1);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setTypeface(null, Typeface.BOLD);
        labels.addView(title);

        TextView count = text("", 12, palette.muted);
        count.setPadding(dp(6), 0, dp(8), 0);
        box.addView(count);

        ImageView arrow = new ImageView(activity);
        arrow.setImageDrawable(icon("next", palette.muted));
        box.addView(arrow, new LinearLayout.LayoutParams(dp(15), dp(15)));

        ImageView pin = new ImageView(activity);
        pin.setImageDrawable(icon("pin", palette.muted));
        LinearLayout.LayoutParams pinSpace = new LinearLayout.LayoutParams(dp(16), dp(16));
        pinSpace.leftMargin = dp(8);
        box.addView(pin, pinSpace);

        ImageView add = new ImageView(activity);
        add.setImageDrawable(icon("plus", palette.foreground));
        add.setPadding(dp(9), dp(9), dp(9), dp(9));
        box.addView(add, new LinearLayout.LayoutParams(dp(36), dp(36)));

        HeaderHolder holder = new HeaderHolder(box, background, folder, title, count, arrow, pin, add);
        box.setTag(holder);
        return holder;
    }

    private int workingCount(String group) {
        int running = 0;
        for (JSONObject chat : groups.get(group)) if (working(chat)) running++;
        return running;
    }

    private void bindHeaderStatus(HeaderHolder holder, JSONObject row, int running, boolean expanded) {
        holder.running = running;
        holder.count.setText(running > 0 ? running + " 工作中" : String.valueOf(row.optInt("count")));
        holder.count.setTextColor(running > 0 ? workingColor() : palette.muted);
        holder.box.setContentDescription(row.optString("groupName", "其他会话") + "，" + (expanded ? "收起" : "展开") + "，" + row.optInt("count") + " 个会话"
            + (running > 0 ? "，" + running + " 个工作中" : ""));
    }

    private void bindHeader(HeaderHolder holder, JSONObject row) {
        holder.bound = row;
        String group = row.optString("groupId");
        boolean emptyState = "empty".equals(group);
        holder.background.setColor(emptyState ? Color.TRANSPARENT : palette.dark ? 0xff213931 : 0xffe6eee9);
        holder.folder.setImageDrawable(icon(
            emptyState ? "search" : ("pinned".equals(group) ? "pin" : "folder"),
            emptyState ? palette.muted : palette.dark ? 0xff9ad8b8 : 0xff245b43
        ));
        String groupName = row.optString("groupName", "其他会话");
        holder.title.setText("chats".equals(group)?"最近":groupName);
        holder.title.setTextColor(emptyState ? palette.muted : palette.foreground);

        if (emptyState || overview) {
            if (overview && !emptyState) holder.title.setText(groupName + " · " + row.optInt("count"));
            holder.count.setVisibility(View.GONE);
            holder.arrow.setVisibility(View.GONE);
            holder.pin.setVisibility(View.GONE);
            holder.add.setVisibility(View.GONE);
            holder.box.setContentDescription(groupName);
            holder.box.setOnClickListener(null);
            holder.box.setClickable(false);
            return;
        }

        holder.count.setVisibility(View.VISIBLE);
        boolean expanded = expanded(group);
        bindHeaderStatus(holder, row, workingCount(group), expanded);
        holder.arrow.setVisibility(View.VISIBLE);
        holder.arrow.animate().cancel();
        holder.arrow.setRotation(expanded ? 90 : 0);
        holder.pin.setVisibility(row.optBoolean("projectPinned") ? View.VISIBLE : View.GONE);

        String baseThreadId = row.optString("baseThreadId");
        if (!baseThreadId.isEmpty()) {
            holder.add.setVisibility(View.VISIBLE);
            holder.add.setContentDescription("在" + groupName + "中新建会话");
            holder.add.setOnClickListener(v -> create.accept(baseThreadId));
        } else {
            holder.add.setVisibility(View.GONE);
            holder.add.setOnClickListener(null);
        }

        holder.box.setClickable(true);
        holder.box.setOnClickListener(v -> {
            if (!query.isEmpty()) return;
            preferences.edit().putBoolean(expansionKey(group), !expanded).apply();
            holder.arrow.animate().rotation(expanded ? 0 : 90).setDuration(140).start();
            if (!expanded) {
                animateGroup = group;
                postDelayed(() -> animateGroup = "", 350);
            }
            postDelayed(() -> rebuild(true), 100);
        });
    }

    private ChatHolder createOrReuseChat(View reused) {
        if (reused instanceof LinearLayout && reused.getTag() instanceof ChatHolder) {
            return (ChatHolder) reused.getTag();
        }
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setPadding(dp(30), dp(4), dp(10), dp(4));
        box.setMinimumHeight(dp(56));
        GradientDrawable background = new GradientDrawable();
        background.setCornerRadius(dp(14));
        box.setBackground(background);

        LinearLayout.LayoutParams space = new LinearLayout.LayoutParams(0, -2, 1);
        space.rightMargin = dp(6);

        TextView title = text("", 15, palette.foreground);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout labels = new LinearLayout(activity);
        labels.setOrientation(LinearLayout.VERTICAL);
        labels.addView(title);
        TextView status = text("", 12, palette.muted);
        status.setSingleLine(true);
        status.setEllipsize(TextUtils.TruncateAt.END);
        labels.addView(status);
        box.addView(labels, space);

        FrameLayout indicator = new FrameLayout(activity);
        box.addView(indicator, new LinearLayout.LayoutParams(dp(20), dp(20)));
        View working = ComposerStatusView.pulseDot(activity, workingColor());
        working.setContentDescription("正在工作");
        working.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        working.setVisibility(View.GONE);
        indicator.addView(working, new FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER));

        View unread = new View(activity);
        GradientDrawable dot = new GradientDrawable();
        dot.setShape(GradientDrawable.OVAL);
        dot.setColor(palette.dark ? 0xff34d177 : 0xff15964e);
        unread.setBackground(dot);
        unread.setContentDescription("有未读回复");
        unread.setVisibility(View.GONE);
        indicator.addView(unread, new FrameLayout.LayoutParams(dp(8), dp(8), Gravity.CENTER));

        ImageView more = new ImageView(activity);
        more.setImageDrawable(icon("more", palette.muted));
        more.setPadding(dp(9), dp(9), dp(9), dp(9));
        box.addView(more, new LinearLayout.LayoutParams(dp(36), dp(36)));

        ChatHolder holder = new ChatHolder(box, background, title, working, unread, status, more);
        box.setTag(holder);
        return holder;
    }

    private int workingColor() { return palette.dark ? 0xff60a5ff : 0xff1266d6; }

    private boolean working(JSONObject row) {
        return legacyGateway ? ConversationStatus.working(row)
            : ConversationStatus.working(row, selected, statuses.working);
    }

    private boolean workingWithId(JSONObject row, String id, boolean isSelected) {
        return legacyGateway ? ConversationStatus.working(row)
            : ConversationStatus.working(row, isSelected, statuses.working.get(id));
    }

    private String workspaceName(JSONObject row) {
        String id = row.optString("workspaceId");
        String name = id.isEmpty() ? null : picker.catalog.label(id);
        return name == null ? row.optString("groupName", "最近") : name;
    }

    private void bindChat(ChatHolder holder, JSONObject row) {
        holder.bound = row;
        String id = row.optString("id");
        boolean isSelected = id.equals(selected);
        holder.background.setColor(isSelected ? (palette.dark ? 0xff24332d : 0xffeff4f1) : Color.TRANSPARENT);
        String name = row.optString("name", "桌面聊天");
        holder.title.setText(name);
        boolean unread = ConversationUnread.isUnread(activity, computer, id);
        ConversationStatus.Task task = ConversationStatus.task(row, workingWithId(row, id, isSelected), unread);
        boolean running = task == ConversationStatus.Task.RUNNING;
        String label = overview ? workspaceName(row) : task.label;
        holder.status.setText(label);
        holder.status.setVisibility(label.isEmpty() ? View.GONE : View.VISIBLE);
        holder.status.setTextColor(overview ? palette.muted : switch (task) {
            case APPROVAL, ANSWER -> palette.dark ? 0xffffc66b : 0xff915100;
            case FAILED -> palette.dark ? 0xffff938d : 0xffb42318;
            case UNREAD -> palette.dark ? 0xff62d9a0 : 0xff11844e;
            default -> workingColor();
        });
        holder.working.setVisibility(running ? View.VISIBLE : View.GONE);
        holder.unread.setVisibility(unread && !running ? View.VISIBLE : View.GONE);
        holder.box.setContentDescription(name + (isSelected ? "，当前会话" : "")
            + (task.label.isEmpty() ? "" : "，" + task.label) + (overview ? "，" + label : ""));
        holder.box.setOnClickListener(v -> {
            ConversationUnread.markRead(activity, computer, id);
            rebuild(false);
            open.accept(id, overview && task == ConversationStatus.Task.APPROVAL);
        });
        holder.more.setContentDescription("会话操作：" + name);
        holder.more.setVisibility(manage == null ? View.GONE : View.VISIBLE);
        holder.more.setOnClickListener(v -> {
            if (manage != null) manage.accept(row, holder.more);
        });
        holder.box.setOnLongClickListener(v -> {
            if (manage == null) return false;
            manage.accept(row, holder.more);
            return true;
        });
        holder.box.animate().cancel();
        if (animateGroup.equals(row.optString("groupId", "chats"))) {
            holder.box.setAlpha(0.3f);
            holder.box.setTranslationY(-dp(4));
            holder.box.animate().alpha(1f).translationY(0f).setDuration(150).start();
        } else {
            holder.box.setAlpha(1f);
            holder.box.setTranslationY(0f);
        }
    }

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            JSONObject state = SessionService.latest;
            if (state == null || !computer.equals(state.optString("computer")) || !statuses.boundTo(computer)) return;
            try {
                updateStatusConnection(state.optBoolean("online"));
                rows = catalogCache.rows(state, activity.getSharedPreferences("dismissedQuestions", Context.MODE_PRIVATE)
                    .getStringSet("keys", java.util.Collections.emptySet()));
                if (picker.update(state)) snapshot.invalidate();
                String active = state.optString("selectedThreadId");
                if (!active.isEmpty() || rows.isEmpty()) selected = active;
                rebuild(false);
            } catch (Exception ignored) {}
        }
    };

    ChatFolders(Activity activity, SidebarStatus statuses, List<JSONObject> rows, WorkspacePicker picker, TextView archiving, Executor worker, Supplier<RemoteApi> onlineApi,
            String computer, String selected,
            BiConsumer<String, Boolean> open, Consumer<String> create, BiConsumer<JSONObject, View> manage) {
        super(activity);
        this.activity = activity;
        this.statuses = statuses;
        statuses.bind(computer);
        statuses.beginRound();
        this.archiving = archiving;
        this.worker = worker;
        this.onlineApi = onlineApi;
        this.computer = computer;
        statusOwner = matchingOwner(onlineApi.get());
        online = statusOwner != null;
        this.rows = rows;
        this.picker = picker;
        picker.selectionChanged = () -> {
            rebuild(true);
            setSelection(0);
        };
        this.snapshot = new FolderSnapshot(computer, ConversationUnread.preferences(activity));
        this.selected = selected;
        this.open = open;
        this.create = create;
        this.manage = manage;
        this.palette = UiPalette.of(activity);
        this.preferences = activity.getSharedPreferences("chatFolders", Context.MODE_PRIVATE);
        this.density = activity.getResources().getDisplayMetrics().density;
        setDivider(null);
        setSelector(android.R.color.transparent);
        setPadding(0, dp(2), 0, dp(8));
        setClipToPadding(false);
        setAdapter(adapter);
        rebuild(true);
    }

    private RemoteApi matchingOwner(RemoteApi owner) {
        return owner != null && computer.equals(owner.fingerprint) ? owner : null;
    }

    private boolean updateStatusConnection(boolean connected) {
        // A route switch or foreground resume can replace the API without an offline broadcast.
        RemoteApi next = connected ? matchingOwner(onlineApi.get()) : null;
        if (online == connected && statusOwner == next) return false;
        stopStatus();
        online = connected;
        statusOwner = next;
        if (online) restartStatus();
        snapshot.invalidate();
        return true;
    }

    private boolean refreshStatusConnection() {
        if (!updateStatusConnection(online)) return false;
        rebuild(false);
        return true;
    }

    private void scheduleStatus(long delay) {
        removeCallbacks(refreshStatus);
        if (online && !legacyGateway && isAttachedToWindow() && getWindowVisibility() == VISIBLE
                && statusChannel == null && statuses.boundTo(computer) && statuses.needsRefresh()) {
            postDelayed(refreshStatus, statuses.refreshDelay(delay, SystemClock.elapsedRealtime()));
        }
    }

    private void finishStatusBatch(boolean emptyResult, boolean workingChanged) {
        long delay = statuses.delayAfterBatch(emptyResult, SystemClock.elapsedRealtime());
        if (delay >= 0) scheduleStatus(delay);
        else incompleteStatus = statuses.roundIncomplete();
        if (workingChanged) rebuild(true, true);
        else if (overview && groups.isEmpty() && delay < 0) rebuild(true);
        else updateOverviewSummary();
    }

    private List<String> visibleIds() {
        List<String> ids = new ArrayList<>();
        int last = Math.min(getLastVisiblePosition(), visible.size() - 1);
        for (int i = Math.max(0, getFirstVisiblePosition()); i <= last && ids.size() < 32; i++) {
            String id = visible.get(i).optString("id");
            if (!headers.containsKey(id) && !id.isEmpty()) ids.add(id);
        }
        return ids;
    }

    private void readCatalogStatus() {
        if (!statuses.boundTo(computer) || refreshStatusConnection()) return;
        RemoteApi owner = statusOwner;
        if (owner == null) {
            // The Activity may receive the online broadcast later. Never poll another computer.
            if (onlineApi.get() == null) scheduleStatus(2000);
            return;
        }
        // Sample the viewport at dispatch; scrolling and filtering must not postpone the batch.
        List<String> ids = statuses.next(visibleIds(), SessionService.archives);
        if (ids.isEmpty()) {
            finishStatusBatch(true, false);
            return;
        }
        RemoteApi channel = owner.readChannel();
        statusChannel = channel;
        statusBatch = ids;
        worker.execute(() -> {
            Map<String,Boolean> result = new HashMap<>();
            int failure = 0;
            try {
                JSONObject request = new JSONObject().put("ids", new JSONArray(ids));
                JSONObject working = channel.call("POST", "/v1/thread-status", request, null, 3000, 6000)
                    .getJSONObject("working");
                for (String id : ids) {
                    Object value = working.opt(id);
                    if (value instanceof Boolean) result.put(id, (Boolean) value);
                }
            } catch (RemoteApi.ApiException error) {
                failure = error.status;
            } catch (Exception ignored) {
                // A partial or failed read is not an idle signal.
            } finally {
                channel.cancel();
            }
            int status = failure;
            activity.runOnUiThread(() -> {
                if (statusChannel != channel) return;
                statusChannel = null;
                statusBatch = null;
                if (!statuses.isPending(ids)) {
                    scheduleStatus(150);
                    return;
                }
                if (refreshStatusConnection()) return;
                if (status == 429) {
                    statuses.gatewayBusy(ids, SystemClock.elapsedRealtime());
                    if (statuses.needsRefresh()) scheduleStatus(0);
                    else {
                        incompleteStatus = true;
                        rebuild(true);
                    }
                    return;
                }
                statuses.completeBatch(ids);
                legacyGateway = status == 404 || status == 501;
                if (legacyGateway) {
                    statuses.clear();
                    rebuild(true);
                    return;
                }
                statuses.noteMissing(ids, result);
                boolean changed = statuses.merge(result, SystemClock.elapsedRealtime());
                finishStatusBatch(result.isEmpty(), changed);
            });
        });
    }

    private void stopStatus() {
        removeCallbacks(refreshStatus);
        if (statusChannel == null) return;
        statusChannel.retireReadChannel();
        statuses.cancelBatch(statusBatch);
        statusBatch = null;
        statusChannel = null;
    }

    private void restartStatus() {
        legacyGateway = incompleteStatus = false;
        statuses.beginRound();
        scheduleStatus(0);
    }

    private void resumeStatus(boolean redraw) {
        if (!statuses.boundTo(computer) || refreshStatusConnection()) return;
        if (redraw) adapter.notifyDataSetChanged();
        scheduleStatus(0);
    }

    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (visibility == VISIBLE) resumeStatus(true);
        else stopStatus();
    }

    private int dp(int value) {
        return Math.round(value * density);
    }

    private UiIcon icon(String name, int color) {
        String key = name + ":" + color;
        UiIcon cached = iconCache.get(key);
        if (cached == null) {
            cached = new UiIcon(name, color);
            iconCache.put(key, cached);
        }
        return cached;
    }

    private TextView text(String value, int size, int color) {
        TextView view = new TextView(activity);
        view.setText(value);
        view.setTextColor(color);
        view.setTextSize(size);
        return view;
    }

    private String expansionKey(String group) {
        String key = expansionKeys.get(group);
        if (key == null) {
            key = computer + ":" + group;
            expansionKeys.put(group, key);
        }
        return key;
    }

    private boolean expanded(String group) {
        if (!query.isEmpty()) return true;
        try {
            return preferences.getBoolean(expansionKey(group), group.equals(snapshot.selectedGroup())
                || "pinned".equals(group) || "chats".equals(group) || group.startsWith("project:"));
        } catch (ClassCastException invalidPreference) {
            return false;
        }
    }

    void query(String value) {
        query = value.trim().toLowerCase(Locale.ROOT);
        rebuild(true);
    }

    void showOverview(boolean enabled) {
        if (overview == enabled) return;
        overview = enabled;
        snapshot.invalidate();
        rebuild(true);
        setSelection(0);
    }

    LinearLayout overviewBar(UiKit ui, Runnable refreshCatalog) {
        LinearLayout bar = new LinearLayout(activity);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        overviewSummary = text("", 13, palette.muted);
        overviewSummary.setPadding(dp(12), 0, 0, 0);
        overviewSummary.setMaxLines(2);
        bar.addView(overviewSummary, new LinearLayout.LayoutParams(0, -2, 1));
        overviewRefresh = ui.icon("reset", "刷新任务状态", false);
        overviewRefresh.setTooltipText("刷新任务状态");
        overviewRefresh.setOnClickListener(v -> {
            RemoteApi owner = matchingOwner(onlineApi.get());
            if (!overview || !online || owner == null || !statuses.boundTo(computer)
                    || statusChannel != null || !legacyGateway && statuses.checking()) return;
            statusOwner = owner;
            restartStatus();
            refreshCatalog.run();
            rebuild(true);
        });
        bar.addView(overviewRefresh, new LinearLayout.LayoutParams(dp(48), dp(48)));
        return bar;
    }

    private void updateOverviewSummary() {
        if (!overview || overviewSummary == null) return;
        boolean checking = !legacyGateway && statuses.checking();
        boolean enabled = statusOwner != null && !checking;
        overviewRefresh.setEnabled(enabled);
        overviewRefresh.setAlpha(enabled ? 1f : .4f);
        UiKit.setPlainText(overviewSummary, ConversationStatus.overviewSummary(visible.size() - headers.size(),
            !query.isEmpty(), statusOwner != null, legacyGateway, checking, incompleteStatus));
    }

    private void rebuild(boolean force) {
        rebuild(force, false);
    }

    private void rebuild(boolean force, boolean fromStatusBatch) {
        if (!statuses.boundTo(computer)) return;
        PendingArchives archives = SessionService.archives;
        boolean refresh = statuses.applySnapshot(rows, archives);
        if (refresh) {
            // Restored and newly unsubscribed rows keep a valid tail in flight.
            if (statusChannel != null && !statuses.isPending(statusBatch)) stopStatus();
            incompleteStatus = false;
            scheduleStatus(150);
        } else if (incompleteStatus && !statuses.roundIncomplete()) {
            // Live updates can fill the last gap without changing the task count.
            incompleteStatus = false;
            force = true;
        }
        String progress = archives.label(computer);
        String workspace = overview ? "" : picker.catalog.selected();
        FolderSnapshot.Filter filter = new FolderSnapshot.Filter(query, selected, progress, workspace, picker.catalog.canCreate());
        boolean changed = snapshot.updateWithIds(rows, filter, archives, this::workingWithId);
        if (!force && !changed && !refresh) return;
        if (!progress.contentEquals(archiving.getText())) archiving.setText(progress);
        if (fromStatusBatch && snapshot.canPatchWorking(overview) && patchWorking()) {
            updateOverviewSummary();
            return;
        }

        int first = getFirstVisiblePosition();
        int offset = getChildCount() == 0 ? 0 : getChildAt(0).getTop();
        if (overview || snapshot.needsGrouping()) rebuildGroups(workspace);

        // Expansion can change independently of the catalog, including during a status refresh.
        visible.clear();
        for (JSONObject header : headers.values()) {
            visible.add(header);
            String groupId = header.optString("groupId");
            List<JSONObject> members = groups.get(groupId);
            if (members != null && (overview || expanded(groupId))) visible.addAll(members);
        }
        updateOverviewSummary();
        adapter.notifyDataSetChanged();
        if (!force) setSelectionFromTop(first, offset);
    }

    private boolean sameExpansion() {
        // A folder click writes the preference before its delayed list rebuild.
        int index = 0;
        for (JSONObject header : headers.values()) {
            if (index >= visible.size() || visible.get(index++) != header) return false;
            String group = header.optString("groupId");
            if (expanded(group)) index += groups.get(group).size();
        }
        return index == visible.size();
    }

    private boolean patchWorking() {
        int first = getFirstVisiblePosition(), count = getChildCount();
        if (groups.isEmpty() || !animateGroup.isEmpty() || !isAttachedToWindow() || isLayoutRequested() || isInLayout()
                || count == 0 || first < 0 || first + count > visible.size() || !overview && !sameExpansion()) return false;

        // Check the entire viewport before touching any recycled child.
        for (int i = 0; i < count; i++) {
            View child = getChildAt(i);
            Object tag = child == null ? null : child.getTag();
            JSONObject row = visible.get(first + i);
            if (tag instanceof HeaderHolder header) {
                if (header.bound != row) return false;
            } else if (!(tag instanceof ChatHolder chat) || chat.bound != row) return false;
        }
        // A stable overview already shows the workspace and the same task group.
        if (overview) return true;
        for (int i = 0; i < count; i++) {
            Object tag = getChildAt(i).getTag();
            if (tag instanceof HeaderHolder header) {
                String group = header.bound.optString("groupId");
                int running = workingCount(group);
                if (header.running != running) bindHeaderStatus(header, header.bound, running, expanded(group));
            } else if (tag instanceof ChatHolder chat) {
                boolean running = ConversationStatus.task(chat.bound, working(chat.bound), false) == ConversationStatus.Task.RUNNING;
                if (chat.working.getVisibility() != (running ? VISIBLE : GONE)) bindChat(chat, chat.bound);
            }
        }
        return true;
    }

    private boolean matchesQuery(JSONObject row) {
        return query.isEmpty()
            || row.optString("name").toLowerCase(Locale.ROOT).contains(query)
            || overview && workspaceName(row).toLowerCase(Locale.ROOT).contains(query)
            || row.optString("groupName").toLowerCase(Locale.ROOT).contains(query);
    }

    private void rebuildGroups(String workspace) {
        headers.clear();
        snapshot.collectGroups(groups, overview, this::matchesQuery);
        expansionKeys.keySet().retainAll(groups.keySet());
        boolean complete = true;
        for (Map.Entry<String, List<JSONObject>> group : groups.entrySet()) {
            try {
                JSONObject source = group.getValue().get(0);
                String groupId = group.getKey();
                JSONObject header = new JSONObject()
                    .put("id", "folder:" + groupId)
                    .put("groupId", groupId)
                    .put("groupName", overview ? groupId : source.optString("groupName", "其他会话"))
                    .put("count", group.getValue().size())
                    .put("projectPinned", source.optBoolean("projectPinned"))
                    .put("baseThreadId", overview ? "" : picker.catalog.creationTarget(source));
                headers.put(header.getString("id"), header);
            } catch (Exception ignored) { complete = false; }
        }
        if (headers.isEmpty()) {
            try {
                JSONObject empty = new JSONObject()
                    .put("id", "folder:empty")
                    .put("groupId", "empty")
                    .put("groupName", !query.isEmpty() ? "没有找到匹配的会话" : overview ?
                        ConversationStatus.emptyOverview(statusOwner != null, legacyGateway, statuses.checking(), incompleteStatus) :
                        workspace.isEmpty() ? "暂无会话" : "此工作区暂无会话")
                    .put("count", 0);
                headers.put("folder:empty", empty);
            } catch (Exception ignored) { complete = false; }
        }
        if (complete) snapshot.grouped();
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        IntentFilter filter = new IntentFilter(SessionService.UPDATE);
        if (Build.VERSION.SDK_INT >= 33) {
            activity.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            activity.registerReceiver(receiver, filter);
        }
        resumeStatus(false);
    }

    @Override protected void onDetachedFromWindow() {
        stopStatus();
        activity.unregisterReceiver(receiver);
        super.onDetachedFromWindow();
    }
}
