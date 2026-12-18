package dev.codexlan.remote;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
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
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import org.json.JSONObject;

/** Virtualized sidebar folders; expansion is remembered independently per computer. */
final class ChatFolders extends ListView {
    private static final int TYPE_HEADER = 0;
    private static final int TYPE_CHAT = 1;

    private final Activity activity;
    private final String computer;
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
        final TextView subtitle;
        final SyncedSpinner working;
        final View unread;
        final ImageView more;

        ChatHolder(LinearLayout box, GradientDrawable background, TextView title, TextView subtitle,
                SyncedSpinner working, View unread, ImageView more) {
            this.box = box;
            this.background = background;
            this.title = title;
            this.subtitle = subtitle;
            this.working = working;
            this.unread = unread;
            this.more = more;
        }
    }

    private static final class SyncedSpinner extends View {
        private static final long ROTATION_PERIOD_MS = 900;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF arc = new RectF();

        SyncedSpinner(Context context, float density, int color) {
            super(context);
            paint.setColor(color);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(Math.max(1f, 2f * density));
            paint.setStrokeCap(Paint.Cap.ROUND);
            setContentDescription("正在工作");
            setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            setFocusable(false);
            setWillNotDraw(false);
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (!isShown()) return;
            float inset = paint.getStrokeWidth() / 2f;
            arc.set(inset, inset, getWidth() - inset, getHeight() - inset);
            float rotation = (SystemClock.uptimeMillis() % ROTATION_PERIOD_MS)
                * 360f / ROTATION_PERIOD_MS;
            canvas.drawArc(arc, -90f + rotation, 280f, false, paint);
            postInvalidateOnAnimation();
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
        holder.background.setColor(emptyState ? Color.TRANSPARENT : (palette.dark ? 0xff303632 : 0xffe6eee8));
        holder.folder.setImageDrawable(icon(
            emptyState ? "search" : ("pinned".equals(group) ? "pin" : "folder"),
            emptyState ? palette.muted : palette.accent
        ));
        String groupName = row.optString("groupName", "其他会话");
        holder.title.setText(groupName);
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
        holder.count.setText(String.valueOf(row.optInt("count")));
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

        holder.box.setContentDescription(groupName + "，" + (expanded ? "收起" : "展开") + "，" + row.optInt("count") + " 个会话");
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
        box.setPadding(dp(38), dp(8), dp(10), dp(8));
        box.setMinimumHeight(dp(66));
        GradientDrawable background = new GradientDrawable();
        background.setCornerRadius(dp(14));
        box.setBackground(background);

        LinearLayout labels = new LinearLayout(activity);
        labels.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams space = new LinearLayout.LayoutParams(0, -2, 1);
        space.rightMargin = dp(6);
        box.addView(labels, space);

        TextView title = text("", 15, palette.foreground);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        labels.addView(title);

        TextView subtitle = text("", 11, palette.muted);
        subtitle.setPadding(0, dp(3), 0, 0);
        labels.addView(subtitle);

        SyncedSpinner working = new SyncedSpinner(activity, density, palette.accent);
        working.setVisibility(View.GONE);
        LinearLayout.LayoutParams workingSpace = new LinearLayout.LayoutParams(dp(20), dp(20));
        workingSpace.rightMargin = dp(8);
        box.addView(working, workingSpace);

        View unread = new View(activity);
        GradientDrawable dot = new GradientDrawable();
        dot.setShape(GradientDrawable.OVAL);
        dot.setColor(0xff0a84ff);
        unread.setBackground(dot);
        unread.setContentDescription("有未读回复");
        unread.setVisibility(View.GONE);
        LinearLayout.LayoutParams unreadSpace = new LinearLayout.LayoutParams(dp(8), dp(8));
        unreadSpace.rightMargin = dp(8);
        box.addView(unread, unreadSpace);

        ImageView more = new ImageView(activity);
        more.setImageDrawable(icon("more", palette.muted));
        more.setPadding(dp(9), dp(9), dp(9), dp(9));
        box.addView(more, new LinearLayout.LayoutParams(dp(36), dp(36)));

        ChatHolder holder = new ChatHolder(box, background, title, subtitle, working, unread, more);
        box.setTag(holder);
        return holder;
    }

    private void bindChat(ChatHolder holder, JSONObject row) {
        String id = row.optString("id");
        boolean isSelected = id.equals(selected);
        holder.background.setColor(isSelected ? (palette.dark ? 0xff232724 : 0xfff0f4f1) : Color.TRANSPARENT);
        String name = row.optString("name", "桌面聊天");
        holder.title.setText(name);
        String detail = isSelected ? "当前会话"
            : row.optBoolean("ready") ? "实时已连接"
            : row.optBoolean("historyReady") ? "历史已同步"
            : "正在同步历史";
        holder.subtitle.setText(detail);
        boolean isWorking = ConversationStatus.working(row);
        boolean unread = !isWorking && ConversationUnread.isUnread(activity, computer, id);
        holder.working.setVisibility(isWorking ? View.VISIBLE : View.GONE);
        holder.unread.setVisibility(unread ? View.VISIBLE : View.GONE);
        holder.box.setContentDescription(name + "，" + detail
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
                rows = ChatCatalog.rows(state);
                String active = state.optString("selectedThreadId");
                if (!active.isEmpty() || rows.isEmpty()) selected = active;
                rebuild(false);
            } catch (Exception ignored) {}
        }
    };

    ChatFolders(Activity activity, List<JSONObject> rows, String computer, String selected,
            Consumer<String> open, Consumer<String> create, BiConsumer<JSONObject, View> manage) {
        super(activity);
        this.activity = activity;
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
        rebuild(true);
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
        return !query.isEmpty() || preferences.getBoolean(computer + ":" + group, current || "pinned".equals(group));
    }

    void query(String value) {
        query = value.trim().toLowerCase(Locale.ROOT);
        rebuild(true);
    }

    private void rebuild(boolean force) {
        StringBuilder next = new StringBuilder(query).append('|').append(selected);
        for (JSONObject row : rows) {
            next.append(row.optString("id"))
                .append(row.optString("name"))
                .append(row.optString("groupId"))
                .append(row.optString("groupName"))
                .append(row.optBoolean("pinned"))
                .append(row.optBoolean("projectPinned"))
                .append(row.optInt("groupOrder"))
                .append(row.optInt("order"))
                .append(row.optBoolean("ready"))
                .append(row.optBoolean("historyReady"))
                .append(row.optString("activeTurnId"))
                .append(row.optString("runtimeStatus"))
                .append(ConversationUnread.turnId(activity, computer, row.optString("id")));
        }
        String nextSignature = next.toString();
        if (!force && nextSignature.equals(signature)) return;
        signature = nextSignature;

        int first = getFirstVisiblePosition();
        int offset = getChildCount() == 0 ? 0 : getChildAt(0).getTop();
        visible.clear();
        headers.clear();
        LinkedHashMap<String, List<JSONObject>> groups = new LinkedHashMap<>();
        for (JSONObject row : rows) {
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
                    .put("baseThreadId", groupId.startsWith("project:") ? source.optString("id") : "");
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
                    .put("groupName", "没有找到匹配的会话")
                    .put("count", 0);
                headers.add("folder:empty");
                visible.add(empty);
            } catch (Exception ignored) {}
        }
        adapter.notifyDataSetChanged();
        if (!force) setSelectionFromTop(first, offset);
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        IntentFilter filter = new IntentFilter(SessionService.UPDATE);
        if (Build.VERSION.SDK_INT >= 33) {
            activity.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            activity.registerReceiver(receiver, filter);
        }
    }

    @Override protected void onDetachedFromWindow() {
        activity.unregisterReceiver(receiver);
        super.onDetachedFromWindow();
    }
}
