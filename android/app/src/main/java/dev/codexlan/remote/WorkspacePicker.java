package dev.codexlan.remote;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Color;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.CheckedTextView;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.json.JSONObject;

final class WorkspacePicker extends LinearLayout {
    final WorkspaceCatalog catalog;
    private final Activity activity;
    private final UiKit ui;
    private final TextView title;
    private final View add;
    private final Consumer<String> create;
    private AlertDialog dialog;
    private Runnable refreshChoices;
    Runnable selectionChanged;

    WorkspacePicker(Activity activity, UiKit ui, WorkspaceCatalog catalog, JSONObject state, Consumer<String> create) {
        super(activity);
        this.activity = activity;
        this.ui = ui;
        this.catalog = catalog;
        this.create = create;
        setGravity(Gravity.CENTER_VERTICAL);
        title = ui.text("", 15, ui.foreground);
        title.setTextIsSelectable(false);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        title.setPadding(ui.dp(12), 0, ui.dp(8), 0);
        title.setBackground(ui.pressable(ui.rounded(0, 8), 8, false));
        title.setOnClickListener(v -> choose(false));
        addView(title, new LayoutParams(0, ui.dp(48), 1));
        add = ui.icon("plus", "在工作区新建会话", false);
        add.setOnClickListener(v -> {
            if (catalog.selected().isEmpty()) choose(true);
            else create.accept("project:" + catalog.selected());
        });
        addView(add, new LayoutParams(ui.dp(48), ui.dp(48)));
        catalog.update(state);
        render();
    }

    boolean update(JSONObject state) {
        String before = catalog.selected();
        if (!catalog.update(state)) return false;
        render();
        if (!before.equals(catalog.selected())) ui.toast("该工作区已不可用，已显示全部会话");
        if (dialog != null) {
            if (catalog.isEmpty() || !catalog.canCreate()) dialog.dismiss();
            else refreshChoices.run();
        }
        return true;
    }

    private void render() {
        setVisibility(catalog.isEmpty() ? GONE : VISIBLE);
        String name = catalog.label(catalog.selected());
        title.setText(name + "  ⌄");
        title.setContentDescription("选择工作区，当前：" + name);
        add.setEnabled(catalog.canCreate());
        add.setAlpha(catalog.canCreate() ? 1f : .4f);
        add.setContentDescription(catalog.selected().isEmpty() ? "选择工作区新建会话" : "在" + name + "中新建会话");
    }

    private void choose(boolean creating) {
        LinearLayout panel = new LinearLayout(activity);
        panel.setOrientation(VERTICAL);
        panel.setPadding(ui.dp(16), ui.dp(4), ui.dp(16), 0);
        EditText search = ui.field("搜索工作区");
        panel.addView(search);
        ListView list = new ListView(activity);
        list.setChoiceMode(ListView.CHOICE_MODE_SINGLE);
        list.setDivider(null);
        TextView empty = ui.text("没有找到匹配的工作区", 14, ui.muted);
        empty.setGravity(Gravity.CENTER);
        panel.addView(empty, new LayoutParams(-1, ui.dp(60)));
        panel.addView(list, new LayoutParams(-1, -2));
        list.setEmptyView(empty);
        List<String> ids = new ArrayList<>();
        ArrayAdapter<String> labels = new ArrayAdapter<String>(activity, android.R.layout.simple_list_item_single_choice) {
            @Override public View getView(int position, View convertView, ViewGroup parent) {
                CheckedTextView row = (CheckedTextView) super.getView(position, convertView, parent);
                row.setTextColor(ui.foreground);
                row.setTextSize(15);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setMinHeight(ui.dp(48));
                row.setPadding(ui.dp(12), 0, ui.dp(12), 0);
                row.setBackground(ui.pressable(ui.rounded(Color.TRANSPARENT, 12), 12, false));
                return row;
            }
        };
        list.setAdapter(labels);
        Runnable refresh = () -> {
            ids.clear();
            ids.addAll(catalog.choices(search.getText().toString(), creating));
            list.clearChoices();
            labels.setNotifyOnChange(false);
            labels.clear();
            for (String id : ids) labels.add(catalog.label(id));
            labels.notifyDataSetChanged();
            int selected = ids.indexOf(catalog.selected());
            if (selected >= 0) list.setItemChecked(selected, true);
        };
        refreshChoices = refresh;
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                refresh.run();
                list.setSelection(0);
            }
            @Override public void afterTextChanged(Editable text) {}
        });
        refresh.run();
        list.setSelection(Math.max(0, ids.indexOf(catalog.selected())));
        dialog = ui.showChatDialog(new AlertDialog.Builder(activity)
            .setTitle(creating ? "在哪个工作区新建会话？" : "选择工作区")
            .setView(panel).setNegativeButton("取消", null));
        dialog.setOnDismissListener(d -> {
            if (dialog == d) { dialog = null; refreshChoices = null; }
        });
        list.setOnItemClickListener((parent, view, index, item) -> {
            if (dialog == null || index < 0 || index >= ids.size()) return;
            String id = ids.get(index);
            dialog.dismiss();
            if (creating) create.accept("project:" + id);
            else if (catalog.select(id)) {
                render();
                selectionChanged.run();
            }
        });
    }

    @Override protected void onDetachedFromWindow() {
        if (dialog != null) dialog.dismiss();
        super.onDetachedFromWindow();
    }
}
