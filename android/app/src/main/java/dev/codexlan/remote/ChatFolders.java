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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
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
    private RemoteApi statusChannel;
    private boolean legacyGateway;
    private boolean checkingIdle;
    private long idleCheckAt;
    private final Runnable refreshStatus = this::readCatalogStatus;
    private String selected;
    private final Consumer<String> open;
    private final Consumer<String> create;
    private final BiConsumer<JSONObject, View> manage;
    private final UiPalette palette;
    private final SharedPreferences preferences;
    private final float density;
    private final Map<String, UiIcon> iconCache = new HashMap<>();

    private List<JSONObject> rows;
    private final List<JSONObject> visible = new ArrayList<>();
    private final Set<String> headers = new HashSet<>();
    private String query = "";
    private String workspace = "";

    void workspace(String id) {
        workspace = id;
        rebuild(true);
        setSelection(0);
    }
    private String signature = "";
    private String animateGroup = "";

    private static final class HeaderHolder {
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
        final LinearLayout box;
        final GradientDrawable background;
        final TextView title;
        final View working;
        final View unread;
        final ImageView more;

        ChatHolder(LinearLayout box, GradientDrawable background, TextView title,
                View working, View unread, ImageView more) {
            this.box = box;
            this.background = background;
            this.title = title;
            this.working = working;
            this.unread = unread;
            this.more = more;
        }
    }

    private final BaseAdapter adapter = new BaseAdapter() {
        @Override public int getCount() { return visible.size(); }
        @Override public JSONObject getItem(int position) { return visible.get(position); }
        @Override public long getItemId(int position) { return position; }
        @Override public int getViewTypeCount() { return 2; }
        @Override public int getItemViewType(int position) {
            return headers.contains(getItem(position).optString("id")) ? TYPE_HEADER : TYPE_CHAT;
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

    private void bindHeader(HeaderHolder holder, JSONObject row) {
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

        if (emptyState) {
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
        int running = 0;
        for (JSONObject chat : groups.get(group)) if (working(chat)) running++;
        holder.count.setText(running > 0 ? running + " 工作中" : String.valueOf(row.optInt("count")));
        holder.count.setTextColor(running > 0 ? workingColor() : palette.muted);
        boolean expanded = expanded(group);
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

        holder.box.setContentDescription(groupName + "，" + (expanded ? "收起" : "展开") + "，" + row.optInt("count") + " 个会话"
            + (running > 0 ? "，" + running + " 个工作中" : ""));
        holder.box.setClickable(true);
        holder.box.setOnClickListener(v -> {
            if (!query.isEmpty()) return;
            preferences.edit().putBoolean(computer + ":" + group, !expanded).apply();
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
        box.setPadding(dp(38), dp(4), dp(10), dp(4));
        box.setMinimumHeight(dp(56));
        GradientDrawable background = new GradientDrawable();
        background.setCornerRadius(dp(14));
        box.setBackground(background);

        LinearLayout.LayoutParams space = new LinearLayout.LayoutParams(0, -2, 1);
        space.rightMargin = dp(6);

        TextView title = text("", 15, palette.foreground);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        box.addView(title, space);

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

        ChatHolder holder = new ChatHolder(box, background, title, working, unread, more);
        box.setTag(holder);
        return holder;
    }

    private int workingColor() { return palette.dark ? 0xff60a5ff : 0xff1266d6; }

    private boolean working(JSONObject row) {
        return legacyGateway ? ConversationStatus.working(row)
            : ConversationStatus.working(row, selected, statuses.working);
    }

    private void bindChat(ChatHolder holder, JSONObject row) {
        String id = row.optString("id");
        boolean isSelected = id.equals(selected);
        holder.background.setColor(isSelected ? (palette.dark ? 0xff24332d : 0xffeff4f1) : Color.TRANSPARENT);
        String name = row.optString("name", "桌面聊天");
        holder.title.setText(name);
        boolean isWorking = working(row);
        boolean unread = !isWorking && ConversationUnread.isUnread(activity, computer, id);
        holder.working.setVisibility(isWorking ? View.VISIBLE : View.GONE);
        holder.unread.setVisibility(unread ? View.VISIBLE : View.GONE);
        holder.box.setContentDescription(name + (isSelected ? "，当前会话" : "")
            + (isWorking ? "，Codex 正在工作" : unread ? "，有未读回复" : ""));
        holder.box.setOnClickListener(v -> {
            ConversationUnread.markRead(activity, computer, id);
            rebuild(false);
            open.accept(id);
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
            if (state == null || !computer.equals(state.optString("computer"))) return;
            try {
                if (!state.optBoolean("online") && (statusChannel != null || !statuses.working.isEmpty())) {
                    stopStatus();
                    scheduleStatus(1000);
                    signature = "";
                }
                rows = ChatCatalog.rows(state);
                String active = state.optString("selectedThreadId");
                if (!active.isEmpty() || rows.isEmpty()) selected = active;
                rebuild(false);
            } catch (Exception ignored) {}
        }
    };

    ChatFolders(Activity activity, SidebarStatus statuses, List<JSONObject> rows, TextView archiving, Executor worker, Supplier<RemoteApi> onlineApi,
            String computer, String selected,
            Consumer<String> open, Consumer<String> create, BiConsumer<JSONObject, View> manage) {
        super(activity);
        this.activity = activity;
        this.statuses = statuses;
        statuses.bind(computer);
        statuses.beginRound();
        this.archiving = archiving;
        this.worker = worker;
        this.onlineApi = onlineApi;
        this.rows = rows;
        this.computer = computer;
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
        setOnScrollListener(new OnScrollListener() {
            private int first = -1, count;
            @Override public void onScrollStateChanged(android.widget.AbsListView view, int state) {}
            @Override public void onScroll(android.widget.AbsListView view, int start, int size, int total) {
                if (start == first && size == count) return;
                first = start;
                count = size;
                scheduleStatus(180);
            }
        });
        rebuild(true);
    }

    private void scheduleStatus(long delay) {
        removeCallbacks(refreshStatus);
        if (!legacyGateway && isAttachedToWindow() && getWindowVisibility() == VISIBLE
                && statusChannel == null && statuses.needsRefresh()) {
            postDelayed(refreshStatus, Math.max(delay, idleCheckAt - SystemClock.elapsedRealtime()));
        }
    }

    private List<String> visibleIds() {
        List<String> ids = new ArrayList<>();
        int last = Math.min(getLastVisiblePosition(), visible.size() - 1);
        for (int i = Math.max(0, getFirstVisiblePosition()); i <= last && ids.size() < 32; i++) {
            String id = visible.get(i).optString("id");
            if (!headers.contains(id) && !id.isEmpty()) ids.add(id);
        }
        return ids;
    }

    private void readCatalogStatus() {
        RemoteApi owner = onlineApi.get();
        if (owner == null || !computer.equals(owner.fingerprint)) {
            scheduleStatus(2000);
            return;
        }
        List<String> catalog = new ArrayList<>();
        for (JSONObject row : rows) {
            String id = row.optString("id");
            if (!id.isEmpty() && !SessionService.archives.hides(computer, id)) catalog.add(id);
        }
        List<String> ids = statuses.next(catalog, visibleIds());
        if (ids.isEmpty()) return;
        RemoteApi channel = owner.readChannel();
        statusChannel = channel;
        worker.execute(() -> {
            Map<String,Boolean> result = new HashMap<>();
            boolean unsupported = false;
            try {
                JSONObject request = new JSONObject().put("ids", new JSONArray(ids));
                JSONObject working = channel.call("POST", "/v1/thread-status", request, null, 3000, 6000)
                    .getJSONObject("working");
                for (String id : ids) {
                    Object value = working.opt(id);
                    if (value instanceof Boolean) result.put(id, (Boolean) value);
                }
            } catch (RemoteApi.ApiException error) {
                unsupported = error.status == 404 || error.status == 501;
            } catch (Exception ignored) {
                // A partial or failed read is not an idle signal.
            } finally {
                channel.cancel();
            }
            boolean legacy = unsupported;
            activity.runOnUiThread(() -> {
                if (statusChannel != channel) return;
                statusChannel = null;
                boolean current = owner == onlineApi.get();
                legacyGateway = current && legacy;
                if (!current || legacyGateway) {
                    if (current && legacyGateway) {
                        statuses.clear();
                        adapter.notifyDataSetChanged();
                    }
                } else if (statuses.merge(result, SystemClock.elapsedRealtime())) {
                    rebuild(true);
                }
                if (statuses.more()) scheduleStatus(result.isEmpty() ? 1000 : 80);
                else if (current && !legacyGateway && !checkingIdle) {
                    long now = SystemClock.elapsedRealtime();
                    long delay = statuses.queueIdleCheck(now);
                    if (delay >= 0) {
                        checkingIdle = true;
                        idleCheckAt = now + delay;
                        scheduleStatus(delay);
                    }
                }
            });
        });
    }

    private void stopStatus() {
        removeCallbacks(refreshStatus);
        if (statusChannel != null) statusChannel.retireReadChannel();
        statusChannel = null;
    }

    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (visibility == VISIBLE) {
            adapter.notifyDataSetChanged();
            scheduleStatus(0);
        } else stopStatus();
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

    private boolean expanded(String group) {
        boolean current = false;
        for (JSONObject row : rows) {
            if (row.optString("id").equals(selected) && row.optString("groupId", "chats").equals(group)) {
                current = true;
                break;
            }
        }
        return !query.isEmpty() || preferences.getBoolean(computer + ":" + group, current || "pinned".equals(group) || "chats".equals(group) || group.startsWith("project:"));
    }

    void query(String value) {
        query = value.trim().toLowerCase(Locale.ROOT);
        rebuild(true);
    }

    private void rebuild(boolean force) {
        PendingArchives archives = SessionService.archives;
        statuses.applySnapshot(rows);
        String progress = archives.label(computer);
        StringBuilder next = new StringBuilder(query).append('|').append(selected).append('|').append(progress);
        for (JSONObject row : rows) {
            if (!workspace.isEmpty() && !workspace.equals(row.optString("workspaceId"))) continue;
            if (archives.hides(computer, row.optString("id"))) continue;
            next.append(row.optString("id"))
                .append(row.optString("name"))
                .append(row.optString("groupId"))
                .append(row.optString("groupName"))
                .append(row.optBoolean("pinned"))
                .append(row.optBoolean("projectPinned"))
                .append(row.optInt("groupOrder"))
                .append(row.optInt("order"))
                .append(row.optBoolean("ready"))
                .append(row.optBoolean("historyPending"))
                .append(row.optBoolean("metadataOnly"))
                .append(working(row))
                .append(row.optString("activeTurnId"))
                .append(row.optString("runtimeStatus"))
                .append(ConversationUnread.turnId(activity, computer, row.optString("id")));
        }
        String nextSignature = next.toString();
        if (!force && nextSignature.equals(signature)) return;
        signature = nextSignature;
        if (!progress.contentEquals(archiving.getText())) archiving.setText(progress);

        int first = getFirstVisiblePosition();
        int offset = getChildCount() == 0 ? 0 : getChildAt(0).getTop();
        visible.clear();
        headers.clear();
        groups.clear();
        for (JSONObject row : rows) {
            if (!workspace.isEmpty() && !workspace.equals(row.optString("workspaceId"))) continue;
            if (archives.hides(computer, row.optString("id"))) continue;
            if (!query.isEmpty()
                && !row.optString("name").toLowerCase(Locale.ROOT).contains(query)
                && !row.optString("groupName").toLowerCase(Locale.ROOT).contains(query)) {
                continue;
            }
            groups.computeIfAbsent(row.optString("groupId", "chats"), k -> new ArrayList<>()).add(row);
        }
        for (Map.Entry<String, List<JSONObject>> group : groups.entrySet()) {
            try {
                JSONObject source = group.getValue().get(0);
                String groupId = group.getKey();
                JSONObject header = new JSONObject()
                    .put("id", "folder:" + groupId)
                    .put("groupId", groupId)
                    .put("groupName", source.optString("groupName", "其他会话"))
                    .put("count", group.getValue().size())
                    .put("projectPinned", source.optBoolean("projectPinned"))
                    .put("baseThreadId", groupId.startsWith("project:") ?
                        (source.optString("workspaceId").isEmpty() ? source.optString("id") : groupId) : "");
                headers.add(header.getString("id"));
                visible.add(header);
                if (expanded(groupId)) visible.addAll(group.getValue());
            } catch (Exception ignored) {}
        }
        if (visible.isEmpty()) {
            try {
                JSONObject empty = new JSONObject()
                    .put("id", "folder:empty")
                    .put("groupId", "empty")
                    .put("groupName", query.isEmpty() ? "暂无会话" : "没有找到匹配的会话")
                    .put("count", 0);
                headers.add("folder:empty");
                visible.add(empty);
            } catch (Exception ignored) {}
        }
        adapter.notifyDataSetChanged();
        if (!force) setSelectionFromTop(first, offset);
        if (force) scheduleStatus(150);
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        IntentFilter filter = new IntentFilter(SessionService.UPDATE);
        if (Build.VERSION.SDK_INT >= 33) {
            activity.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            activity.registerReceiver(receiver, filter);
        }
        scheduleStatus(0);
    }

    @Override protected void onDetachedFromWindow() {
        stopStatus();
        activity.unregisterReceiver(receiver);
        super.onDetachedFromWindow();
    }
}
