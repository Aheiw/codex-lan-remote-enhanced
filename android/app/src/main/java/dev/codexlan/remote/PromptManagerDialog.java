package dev.codexlan.remote;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.function.Supplier;
import org.json.JSONArray;
import org.json.JSONObject;

/** Manages Codex-X saved and built-in AGENTS.md instruction templates via the desktop gateway. */
final class PromptManagerDialog {
    private static final String TAB_SAVED = "saved";
    private static final String TAB_BUILTIN = "builtin";

    private final Activity activity;
    private final UiKit ui;
    private final ExecutorService worker;
    private final Supplier<RemoteApi> apiSupplier;

    private Dialog dialog;
    private String activeTab = TAB_SAVED;
    private JSONObject lastData;
    private boolean loading;

    private TextView statusTitle, statusPreview, unavailableHint;
    private Button disableBtn, tabSavedBtn, tabBuiltinBtn, createBtn;
    private LinearLayout listContainer;

    PromptManagerDialog(Activity activity, UiKit ui, ExecutorService worker, Supplier<RemoteApi> apiSupplier) {
        this.activity = activity;
        this.ui = ui;
        this.worker = worker;
        this.apiSupplier = apiSupplier;
    }

    void close() {
        if (dialog != null && dialog.isShowing()) dialog.dismiss();
        dialog = null;
    }

    void open() {
        close();
        RemoteApi api = apiSupplier.get();
        if (api == null) {
            ui.toast("请先配对并连接电脑");
            return;
        }
        Dialog d = ui.fullscreenDialog();
        dialog = d;
        LinearLayout page = ui.panel(d, "Codex-X 提示词");

        LinearLayout statusCard = ui.vertical();
        statusCard.setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12));
        statusCard.setBackground(ui.cardSurface(35, 39, 43, 16));
        LinearLayout.LayoutParams statusParams = new LinearLayout.LayoutParams(-1, -2);
        statusParams.topMargin = ui.dp(6);
        page.addView(statusCard, statusParams);

        statusTitle = ui.text("正在读取提示词…", 14, ui.foreground);
        statusTitle.setTypeface(null, Typeface.BOLD);
        statusTitle.setPadding(0, 0, 0, ui.dp(4));
        statusCard.addView(statusTitle);

        statusPreview = ui.text("", 12, ui.muted);
        statusPreview.setMaxLines(2);
        statusPreview.setEllipsize(TextUtils.TruncateAt.END);
        statusPreview.setPadding(0, 0, 0, ui.dp(8));
        statusCard.addView(statusPreview);

        LinearLayout statusActions = new LinearLayout(activity);
        statusActions.setGravity(Gravity.CENTER_VERTICAL);
        disableBtn = compactActionButton("停用当前", false);
        disableBtn.setVisibility(View.GONE);
        disableBtn.setOnClickListener(v -> runMutation("/v1/prompts/disable", new JSONObject(), "已停用 Codex-X 提示词"));
        statusActions.addView(disableBtn, compactParams(0));

        Button refreshBtn = compactActionButton("刷新", false);
        refreshBtn.setOnClickListener(v -> reload());
        statusActions.addView(refreshBtn, compactParams(ui.dp(8)));

        createBtn = compactActionButton("+ 新建", true);
        createBtn.setOnClickListener(v -> openSavedEditor(null));
        LinearLayout.LayoutParams createParams = new LinearLayout.LayoutParams(-2, ui.dp(34));
        createParams.leftMargin = ui.dp(8);
        statusActions.addView(createBtn, createParams);

        statusCard.addView(statusActions);

        LinearLayout tabs = new LinearLayout(activity);
        tabs.setPadding(ui.dp(4), ui.dp(4), ui.dp(4), ui.dp(4));
        tabs.setBackground(ui.cardSurface(31, 31, 33, 14));
        LinearLayout.LayoutParams tabRowParams = new LinearLayout.LayoutParams(-1, -2);
        tabRowParams.topMargin = ui.dp(10);
        tabRowParams.bottomMargin = ui.dp(10);
        page.addView(tabs, tabRowParams);

        tabSavedBtn = segmentButton("我的提示词");
        tabBuiltinBtn = segmentButton("内置模板");
        tabSavedBtn.setOnClickListener(v -> switchTab(TAB_SAVED));
        tabBuiltinBtn.setOnClickListener(v -> switchTab(TAB_BUILTIN));
        tabs.addView(tabSavedBtn, new LinearLayout.LayoutParams(0, ui.dp(36), 1));
        LinearLayout.LayoutParams secondTab = new LinearLayout.LayoutParams(0, ui.dp(36), 1);
        secondTab.leftMargin = ui.dp(4);
        tabs.addView(tabBuiltinBtn, secondTab);

        unavailableHint = ui.text("", 13, ui.muted);
        unavailableHint.setVisibility(View.GONE);
        page.addView(unavailableHint);

        ScrollView scroll = new ScrollView(activity);
        scroll.setVerticalScrollBarEnabled(true);
        listContainer = ui.vertical();
        scroll.addView(listContainer);
        page.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

        updateTabStyles();
        d.setOnDismissListener(ignored -> {
            if (dialog == d) dialog = null;
        });
        d.show();
        reload();
    }

    private void switchTab(String tab) {
        if (tab.equals(activeTab)) return;
        activeTab = tab;
        updateTabStyles();
        renderList();
    }

    private void updateTabStyles() {
        if (tabSavedBtn == null || tabBuiltinBtn == null) return;
        styleSegment(tabSavedBtn, TAB_SAVED.equals(activeTab));
        styleSegment(tabBuiltinBtn, TAB_BUILTIN.equals(activeTab));
        if (createBtn != null) {
            createBtn.setVisibility(TAB_SAVED.equals(activeTab) ? View.VISIBLE : View.GONE);
        }
    }

    private Button segmentButton(String label) {
        Button b = new Button(activity);
        b.setText(label);
        b.setTextSize(13);
        b.setAllCaps(false);
        b.setSingleLine(true);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setPadding(ui.dp(10), 0, ui.dp(10), 0);
        return b;
    }

    private void styleSegment(Button button, boolean selected) {
        if (selected) {
            button.setBackground(ui.pressable(ui.rounded(ui.accent, 10), 10, true));
            button.setTextColor(ui.background);
            button.setTypeface(null, Typeface.BOLD);
        } else {
            button.setBackground(ui.pressable(ui.rounded(android.graphics.Color.TRANSPARENT, 10), 10, false));
            button.setTextColor(ui.muted);
            button.setTypeface(null, Typeface.NORMAL);
        }
    }

    private Button compactActionButton(String label, boolean primary) {
        Button b = new Button(activity);
        b.setText(label);
        b.setTextSize(12);
        b.setAllCaps(false);
        b.setSingleLine(true);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setPadding(ui.dp(12), 0, ui.dp(12), 0);
        if (primary) {
            b.setBackground(ui.pressable(ui.rounded(ui.accent, 12), 12, true));
            b.setTextColor(ui.background);
        } else {
            b.setBackground(ui.pressable(ui.rounded(ui.surface(52, 52, 56), 12), 12, false));
            b.setTextColor(ui.foreground);
        }
        return b;
    }

    private LinearLayout.LayoutParams compactParams(int leftMargin) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-2, ui.dp(34));
        p.leftMargin = leftMargin;
        return p;
    }

    private void reload() {
        RemoteApi api = apiSupplier.get();
        if (api == null || loading) return;
        loading = true;
        worker.execute(() -> {
            try {
                JSONObject data = api.call("GET", "/v1/prompts", null, null);
                activity.runOnUiThread(() -> {
                    loading = false;
                    if (dialog == null || !dialog.isShowing()) return;
                    lastData = data;
                    renderAll();
                });
            } catch (Exception error) {
                activity.runOnUiThread(() -> {
                    loading = false;
                    if (dialog == null || !dialog.isShowing()) return;
                    String msg = error.getMessage();
                    if (msg != null && (msg.contains("404") || msg.contains("接口不存在") || msg.contains("501"))) {
                        statusTitle.setText("电脑插件暂未支持提示词管理");
                        statusPreview.setText("请把电脑端手机连接插件同步到最新版本后再试。");
                    } else {
                        statusTitle.setText("读取失败");
                        statusPreview.setText(ui.error(error));
                    }
                    disableBtn.setVisibility(View.GONE);
                });
            }
        });
    }

    private void runMutation(String path, JSONObject payload, String toastMsg) {
        RemoteApi api = apiSupplier.get();
        if (api == null) return;
        String key = UUID.randomUUID().toString();
        worker.execute(() -> {
            try {
                JSONObject data = api.call("POST", path, payload, key);
                activity.runOnUiThread(() -> {
                    if (toastMsg != null && !toastMsg.isEmpty()) ui.toast(toastMsg);
                    if (dialog == null || !dialog.isShowing()) return;
                    lastData = data;
                    renderAll();
                });
            } catch (Exception error) {
                activity.runOnUiThread(() -> ui.toast(ui.error(error)));
            }
        });
    }

    private void renderAll() {
        if (lastData == null) return;
        JSONObject active = lastData.optJSONObject("active");
        boolean enabled = active != null && active.optBoolean("enabled");
        boolean malformed = active != null && active.optBoolean("malformed");
        if (malformed) {
            statusTitle.setText("AGENTS.md 受管标记异常");
            statusPreview.setText(active.optString("error", "请先在电脑修复 BEGIN/END 标记"));
            disableBtn.setVisibility(View.GONE);
        } else if (enabled) {
            String kindLabel = "saved".equals(active.optString("kind")) ? "自定义"
                : "builtin".equals(active.optString("kind")) ? "内置模板" : "受管区块";
            statusTitle.setText("当前启用：" + active.optString("title", "未命名") + "（" + kindLabel + "）");
            String body = active.optString("content", "").trim();
            statusPreview.setText(body.isEmpty() ? "（空内容）" : body);
            disableBtn.setVisibility(View.VISIBLE);
        } else {
            statusTitle.setText("当前未启用 Codex-X 提示词");
            boolean hasExternal = active != null && active.optBoolean("hasExternal");
            statusPreview.setText(hasExternal
                ? "AGENTS.md 里当前为你自己手写的内容；启用下方模板后会保留原有内容。"
                : "从下方选择一套提示词启用，会自动写入电脑的 AGENTS.md。");
            disableBtn.setVisibility(View.GONE);
        }

        if (!lastData.optBoolean("available")) {
            unavailableHint.setText(lastData.optString("reason", "未检测到 Codex-X 提示词数据库"));
            unavailableHint.setVisibility(View.VISIBLE);
        } else {
            unavailableHint.setVisibility(View.GONE);
        }
        renderList();
    }

    private void renderList() {
        if (listContainer == null || lastData == null) return;
        listContainer.removeAllViews();
        boolean isSaved = TAB_SAVED.equals(activeTab);
        JSONArray items = lastData.optJSONArray(isSaved ? "saved" : "builtin");
        if (items == null || items.length() == 0) {
            listContainer.addView(ui.text(isSaved ? "还没有保存的提示词，点上方「+ 新建」即可添加。" : "暂无内置模板缓存。", 13, ui.muted));
            return;
        }
        JSONObject active = lastData.optJSONObject("active");
        String activeKind = active != null && active.optBoolean("enabled") ? active.optString("kind") : "";
        String activeId = active != null && active.optBoolean("enabled") ? active.optString("templateId") : "";

        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null) continue;
            String id = item.optString("id");
            String title = item.optString("title", id);
            String content = item.optString("content", "");
            boolean overridden = item.optBoolean("overridden");
            boolean isCurrent = activeKind.equals(isSaved ? TAB_SAVED : TAB_BUILTIN) && activeId.equals(id);

            LinearLayout card = ui.vertical();
            card.setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12));
            card.setBackground(isCurrent ? ui.cardSurface(30, 52, 42, 16) : ui.cardSurface(31, 31, 33, 16));

            LinearLayout head = new LinearLayout(activity);
            head.setGravity(Gravity.CENTER_VERTICAL);
            TextView titleView = ui.text(title, 15, ui.foreground);
            titleView.setTypeface(null, Typeface.BOLD);
            titleView.setTextIsSelectable(false);
            titleView.setPadding(0, 0, 0, 0);
            head.addView(titleView, new LinearLayout.LayoutParams(0, -2, 1));
            if (isCurrent) {
                TextView badge = ui.text("已启用", 11, ui.accent);
                badge.setTextIsSelectable(false);
                badge.setPadding(ui.dp(8), ui.dp(2), ui.dp(8), ui.dp(2));
                head.addView(badge);
            } else if (!isSaved && overridden) {
                TextView badge = ui.text("已改写", 11, ui.muted);
                badge.setTextIsSelectable(false);
                badge.setPadding(ui.dp(8), ui.dp(2), ui.dp(8), ui.dp(2));
                head.addView(badge);
            }
            card.addView(head);

            TextView preview = ui.text(content.trim(), 12, ui.muted);
            preview.setTextIsSelectable(false);
            preview.setMaxLines(2);
            preview.setEllipsize(TextUtils.TruncateAt.END);
            preview.setPadding(0, ui.dp(6), 0, ui.dp(8));
            card.addView(preview);

            LinearLayout actions = new LinearLayout(activity);
            actions.setGravity(Gravity.CENTER_VERTICAL);
            Button toggleBtn = compactActionButton(isCurrent ? "停用" : "启用", !isCurrent);
            toggleBtn.setOnClickListener(v -> {
                if (isCurrent) {
                    runMutation("/v1/prompts/disable", new JSONObject(), "已停用 " + title);
                } else {
                    try {
                        runMutation(
                            "/v1/prompts/activate",
                            new JSONObject().put("kind", isSaved ? TAB_SAVED : TAB_BUILTIN).put("id", id),
                            "已启用 " + title
                        );
                    } catch (Exception ignored) {}
                }
            });
            actions.addView(toggleBtn, compactParams(0));

            Button editBtn = compactActionButton("编辑", false);
            editBtn.setOnClickListener(v -> {
                if (isSaved) openSavedEditor(item);
                else openBuiltinEditor(item);
            });
            actions.addView(editBtn, compactParams(ui.dp(8)));

            if (isSaved) {
                Button delBtn = compactActionButton("删除", false);
                delBtn.setOnClickListener(v -> new AlertDialog.Builder(activity)
                    .setTitle("删除提示词？")
                    .setMessage("将从 Codex-X 提示词库中删除「" + title + "」。")
                    .setPositiveButton("删除", (d, w) -> {
                        try {
                            runMutation("/v1/prompts/delete", new JSONObject().put("id", id), "已删除 " + title);
                        } catch (Exception ignored) {}
                    })
                    .setNegativeButton("取消", null)
                    .show());
                actions.addView(delBtn, compactParams(ui.dp(8)));
            } else if (overridden) {
                Button resetBtn = compactActionButton("恢复默认", false);
                resetBtn.setOnClickListener(v -> {
                    try {
                        runMutation("/v1/prompts/builtin-reset", new JSONObject().put("id", id), "已恢复默认模板");
                    } catch (Exception ignored) {}
                });
                actions.addView(resetBtn, compactParams(ui.dp(8)));
            }

            card.addView(actions);
            card.setOnClickListener(v -> {
                if (isSaved) openSavedEditor(item);
                else openBuiltinEditor(item);
            });

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            if (i > 0) lp.topMargin = ui.dp(10);
            listContainer.addView(card, lp);
        }
    }

    private void openSavedEditor(JSONObject existing) {
        boolean isEdit = existing != null;
        Dialog editDialog = ui.fullscreenDialog();
        LinearLayout page = ui.panel(editDialog, isEdit ? "编辑提示词" : "新建提示词");

        EditText titleInput = ui.field("提示词名称（如：猫娘、代码审查）");
        if (isEdit) titleInput.setText(existing.optString("title", ""));
        page.addView(titleInput);

        EditText contentInput = ui.field("输入系统提示词内容…");
        contentInput.setSingleLine(false);
        contentInput.setGravity(Gravity.TOP | Gravity.START);
        contentInput.setMinLines(8);
        contentInput.setVerticalScrollBarEnabled(true);
        if (isEdit) contentInput.setText(existing.optString("content", ""));
        LinearLayout.LayoutParams contentParams = new LinearLayout.LayoutParams(-1, 0, 1);
        contentParams.topMargin = ui.dp(10);
        page.addView(contentInput, contentParams);

        Button saveBtn = ui.button(isEdit ? "保存修改" : "保存提示词");
        saveBtn.setOnClickListener(v -> {
            String title = titleInput.getText().toString().trim();
            String content = contentInput.getText().toString().trim();
            if (title.isEmpty()) {
                ui.toast("请输入提示词名称");
                return;
            }
            if (content.isEmpty()) {
                ui.toast("请输入提示词内容");
                return;
            }
            try {
                JSONObject body = new JSONObject().put("title", title).put("content", content);
                if (isEdit) body.put("id", existing.optString("id"));
                editDialog.dismiss();
                runMutation("/v1/prompts/save", body, "已保存 " + title);
            } catch (Exception ignored) {}
        });
        page.addView(saveBtn);
        editDialog.show();
    }

    private void openBuiltinEditor(JSONObject item) {
        String id = item.optString("id");
        String title = item.optString("title", id);
        Dialog editDialog = ui.fullscreenDialog();
        LinearLayout page = ui.panel(editDialog, title);

        TextView note = ui.text("修改内置模板会保存为 Codex-X 的模板覆盖（不会丢掉原模板，可随时恢复默认）。", 12, ui.muted);
        page.addView(note);

        EditText contentInput = ui.field("模板内容");
        contentInput.setSingleLine(false);
        contentInput.setGravity(Gravity.TOP | Gravity.START);
        contentInput.setMinLines(8);
        contentInput.setVerticalScrollBarEnabled(true);
        contentInput.setText(item.optString("content", ""));
        LinearLayout.LayoutParams contentParams = new LinearLayout.LayoutParams(-1, 0, 1);
        contentParams.topMargin = ui.dp(8);
        page.addView(contentInput, contentParams);

        Button saveBtn = ui.button("保存覆盖");
        saveBtn.setOnClickListener(v -> {
            String content = contentInput.getText().toString().trim();
            if (content.isEmpty()) {
                ui.toast("模板内容不能为空");
                return;
            }
            try {
                editDialog.dismiss();
                runMutation("/v1/prompts/builtin-override", new JSONObject().put("id", id).put("content", content), "已更新内置模板");
            } catch (Exception ignored) {}
        });
        page.addView(saveBtn);
        editDialog.show();
    }
}
