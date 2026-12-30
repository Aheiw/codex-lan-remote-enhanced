package dev.codexlan.remote;

import android.app.Activity;
import android.app.Dialog;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONObject;

/** Browses desktop-issued folder IDs. A selection becomes a draft only on confirmation. */
final class ComputerFilePicker {
    private final UiKit ui;
    private final Dialog dialog;
    private final RemoteApi channel;
    private final String chat;
    private final Executor worker;
    private final List<JSONObject> folders = new ArrayList<>();
    private final List<JSONObject> entries = new ArrayList<>();
    private final Map<String,JSONObject> selected = new LinkedHashMap<>();
    private final ListView list;
    private final HorizontalScrollView breadcrumbScroll;
    private final LinearLayout breadcrumbRow;
    private final CheckBox currentFolder;
    private final EditText search;
    private final Button status, add;
    private final FileAdapter adapter = new FileAdapter();
    private final Runnable filter;
    private volatile int generation;
    private volatile boolean closed;
    private boolean descending;
    private String query="";

    ComputerFilePicker(Activity activity, RemoteApi api, String chat, Executor worker, Consumer<Collection<JSONObject>> confirm,Consumer<Collection<JSONObject>> download) {
        this.chat = chat;
        this.worker = worker;
        channel = api.readChannel();
        ui = new UiKit(activity, UiPalette.of(activity));
        dialog = ui.fullscreenDialog();
        LinearLayout page = ui.panel(dialog, "电脑文件", this::back);
        dialog.setOnKeyListener((d, key, event) -> {
            if (key != KeyEvent.KEYCODE_BACK) return false;
            if (event.getAction() == KeyEvent.ACTION_UP) back();
            return true;
        });
        breadcrumbScroll = new HorizontalScrollView(activity);
        breadcrumbScroll.setHorizontalScrollBarEnabled(false);
        breadcrumbRow = new LinearLayout(activity);
        breadcrumbRow.setGravity(Gravity.CENTER_VERTICAL);
        breadcrumbScroll.addView(breadcrumbRow, new HorizontalScrollView.LayoutParams(-2, -2));
        LinearLayout.LayoutParams breadcrumbSpace = new LinearLayout.LayoutParams(-1, ui.dp(44));
        page.addView(breadcrumbScroll, breadcrumbSpace);
        LinearLayout tools=new LinearLayout(activity);
        search = new EditText(activity);
        search.setSingleLine(true);search.setHint("搜索当前目录");search.setTextColor(ui.foreground);search.setHintTextColor(ui.muted);
        filter=()->{
            if (closed || !dialog.isShowing()) return;
            query=search.getText().toString();
            load(0);
        };
        dialog.setOnDismissListener(d -> {
            closed = true;
            generation++;
            search.removeCallbacks(filter);
            channel.retireReadChannel();
        });
        search.addTextChangedListener(new android.text.TextWatcher(){
            public void beforeTextChanged(CharSequence s,int start,int count,int after){}
            public void onTextChanged(CharSequence s,int start,int before,int count){}
            public void afterTextChanged(android.text.Editable text){search.removeCallbacks(filter);search.postDelayed(filter,300);}
        });
        tools.addView(search,new LinearLayout.LayoutParams(0,-2,1));
        Button sort=ui.secondaryButton("名称 ↑");
        sort.setOnClickListener(v->{descending=!descending;sort.setText(descending?"名称 ↓":"名称 ↑");load(0);});
        tools.addView(sort);page.addView(tools);
        currentFolder = new CheckBox(activity);
        currentFolder.setText("选择当前文件夹");
        currentFolder.setTextColor(ui.foreground);
        currentFolder.setTextSize(14);
        currentFolder.setMinHeight(ui.dp(48));
        currentFolder.setVisibility(View.GONE);
        currentFolder.setOnClickListener(v -> toggle(folders.get(folders.size() - 1)));
        page.addView(currentFolder, new LinearLayout.LayoutParams(-1, -2));
        list = new ListView(activity);
        list.setDivider(null);
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, index, id) -> choose(entries.get(index)));
        page.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
        status = ui.secondaryButton("");
        page.addView(status, new LinearLayout.LayoutParams(-1, -2));
        add = ui.button("");
        add.setOnClickListener(v -> {
            dialog.dismiss();
            confirm.accept(new ArrayList<>(selected.values()));
        });
        page.addView(add);
        Button save=ui.secondaryButton("下载所选文件或文件夹");
        save.setOnClickListener(v->{
            if(selected.isEmpty()){ui.toast("请先选择文件或文件夹");return;}
            dialog.dismiss();download.accept(new ArrayList<>(selected.values()));
        });
        page.addView(save);
        updateCount();
    }

    void show() {
        dialog.show();
        load(0);
    }

    void dismiss() { dialog.dismiss(); }

    private void back() {
        if (folders.isEmpty()) dialog.dismiss();
        else {
            folders.remove(folders.size() - 1);
            load(0);
        }
    }

    private void navigateTo(int folderCount) {
        while (folders.size() > folderCount) folders.remove(folders.size() - 1);
        load(0);
    }

    private void updateBreadcrumbs() {
        breadcrumbRow.removeAllViews();
        addBreadcrumb("这台电脑", 0, folders.isEmpty());
        for (int i = 0; i < folders.size(); i++) {
            TextView separator = ui.text("›", 14, ui.muted);
            separator.setTextIsSelectable(false);
            separator.setPadding(ui.dp(2), 0, ui.dp(2), 0);
            breadcrumbRow.addView(separator, new LinearLayout.LayoutParams(-2, -1));
            addBreadcrumb(folders.get(i).optString("name"), i + 1, i == folders.size() - 1);
        }
        breadcrumbScroll.post(() -> breadcrumbScroll.fullScroll(View.FOCUS_RIGHT));
    }

    private void addBreadcrumb(String name, int folderCount, boolean current) {
        TextView crumb = ui.text(name, 14, current ? ui.accent : ui.muted);
        crumb.setTextIsSelectable(false);
        crumb.setSingleLine(true);
        crumb.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        crumb.setPadding(ui.dp(8), 0, ui.dp(8), 0);
        crumb.setGravity(Gravity.CENTER);
        crumb.setBackground(ui.pressable(ui.rounded(android.graphics.Color.TRANSPARENT, 8), 8, false));
        crumb.setContentDescription("打开" + name);
        crumb.setOnClickListener(v -> navigateTo(folderCount));
        breadcrumbRow.addView(crumb, new LinearLayout.LayoutParams(-2, -1));
    }

    private void choose(JSONObject entry) {
        if (entry.optBoolean("directory")) {
            folders.add(entry);
            load(0);
        } else toggle(entry);
    }

    private void toggle(JSONObject entry) {
        String id = entry.optString("id");
        if (selected.remove(id) == null) selected.put(id, entry);
        adapter.notifyDataSetChanged();
        updateCount();
    }

    private void updateCount() {
        JSONObject current = folders.isEmpty() ? null : folders.get(folders.size() - 1);
        boolean canChoose = current != null && current.optBoolean("selectable");
        currentFolder.setVisibility(canChoose ? View.VISIBLE : View.GONE);
        currentFolder.setChecked(canChoose && selected.containsKey(current.optString("id")));
        add.setEnabled(!selected.isEmpty());
        add.setAlpha(selected.isEmpty() ? .5f : 1f);
        add.setText(selected.isEmpty() ? "添加到草稿" : "添加到草稿（" + selected.size() + "）");
    }

    private void load(int offset) {
        if (closed || !dialog.isShowing()) return;
        search.removeCallbacks(filter);
        int request = ++generation;
        channel.cancel();
        String directory = folders.isEmpty() ? "" : folders.get(folders.size() - 1).optString("id");
        if (offset == 0) {
            entries.clear();
            adapter.notifyDataSetChanged();
            updateBreadcrumbs();
            updateCount();
        }
        status.setVisibility(View.VISIBLE);
        status.setEnabled(false);
        status.setText("正在读取电脑文件…");
        String filter=query;
        boolean reverse=descending;
        worker.execute(() -> {
            if (request != generation || closed) return;
            try {
                JSONObject body = new JSONObject().put("threadId", chat).put("id", directory).put("offset", offset)
                    .put("query",filter).put("descending",reverse);
                JSONObject reply = channel.call("POST", "/v1/computer-files/list", body, null);
                JSONArray rows = reply.getJSONArray("entries");
                ui.activity.runOnUiThread(() -> {
                    if (request != generation || closed || !dialog.isShowing()) return;
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject row = rows.optJSONObject(i);
                        if (row != null && !row.optString("id").isEmpty()) entries.add(row);
                    }
                    adapter.notifyDataSetChanged();
                    if (offset == 0) list.setSelection(0);
                    if (entries.isEmpty()) showAction("暂无可选文件 · 刷新", 0);
                    else if (reply.has("next")) showAction("加载更多", reply.optInt("next"));
                    else status.setVisibility(View.GONE);
                });
            } catch (Exception error) {
                if (request != generation || closed) return;
                String message = error instanceof RemoteApi.ApiException && ((RemoteApi.ApiException) error).status == 404
                    ? "请更新电脑端手机连接插件" : ui.error(error);
                ui.activity.runOnUiThread(() -> {
                    if (request == generation && !closed && dialog.isShowing()) showAction(message + " · 重试", offset);
                });
            }
        });
    }

    private void showAction(String message, int offset) {
        status.setEnabled(true);
        status.setText(message);
        status.setOnClickListener(v -> load(offset));
    }

    private final class FileAdapter extends BaseAdapter {
        @Override public int getCount() { return entries.size(); }
        @Override public JSONObject getItem(int index) { return entries.get(index); }
        @Override public long getItemId(int index) { return index; }
        @Override public View getView(int index, View recycled, ViewGroup parent) {
            LinearLayout row = (LinearLayout) recycled;
            if (row == null) {
                row = new LinearLayout(ui.activity);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setMinimumHeight(ui.dp(58));
                row.setPadding(ui.dp(8), 0, ui.dp(4), 0);
                row.addView(new ImageView(ui.activity), ui.dp(24), ui.dp(24));
                TextView label = ui.text("", 15, ui.foreground);
                label.setTextIsSelectable(false);
                label.setPadding(ui.dp(12), ui.dp(8), ui.dp(8), ui.dp(8));
                label.setMaxLines(3);
                label.setEllipsize(TextUtils.TruncateAt.END);
                row.addView(label, new LinearLayout.LayoutParams(0, -2, 1));
                row.addView(new ImageView(ui.activity), ui.dp(22), ui.dp(22));
                CheckBox check = new CheckBox(ui.activity);
                check.setFocusable(false);
                check.setGravity(Gravity.CENTER_VERTICAL);
                row.addView(check, ui.dp(48), ui.dp(48));
            }
            JSONObject item = getItem(index);
            boolean folder = item.optBoolean("directory");
            ((ImageView)row.getChildAt(0)).setImageDrawable(new UiIcon(folder ? "folder" : "file", ui.accent));
            ((TextView)row.getChildAt(1)).setText(item.optString("name"));
            ImageView arrow = (ImageView)row.getChildAt(2);
            arrow.setImageDrawable(new UiIcon("next", ui.muted));
            arrow.setVisibility(folder ? View.VISIBLE : View.GONE);
            CheckBox check = (CheckBox)row.getChildAt(3);
            check.setVisibility(item.optBoolean("selectable", !folder) ? View.VISIBLE : View.GONE);
            check.setContentDescription((folder ? "选择文件夹 " : "选择文件 ") + item.optString("name"));
            check.setChecked(selected.containsKey(item.optString("id")));
            check.setOnClickListener(v -> toggle(item));
            return row;
        }
    }
}
