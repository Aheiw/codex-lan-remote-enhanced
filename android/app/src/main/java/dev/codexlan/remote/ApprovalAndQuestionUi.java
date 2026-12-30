package dev.codexlan.remote;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.graphics.Typeface;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import org.json.JSONArray;
import org.json.JSONObject;

/** Builds inline question cards, manages reply drafts, and presents command/file approval dialogs. */
final class ApprovalAndQuestionUi {
    interface Host {
        RemoteApi api();
        int generation();
        String selectedThreadId();
        boolean isSending();
        boolean canRespond(String chat, String field, JSONObject request);
        void sendCommand(JSONObject payload);
        void onQuestionDismissed();
    }

    private final Activity activity;
    private final UiKit ui;
    private final Host host;
    private final Map<String, String> questionDrafts = new HashMap<>();
    private final Map<String, String> secretQuestionDrafts = new HashMap<>();

    ApprovalAndQuestionUi(Activity activity, UiKit ui, Host host) {
        this.activity = activity;
        this.ui = ui;
        this.host = host;
    }

    String dismissalKey(JSONObject request) {
        RemoteApi currentApi = host.api();
        return ConversationStatus.dismissalKey(currentApi == null ? "" : currentApi.fingerprint,
            host.selectedThreadId(), request);
    }

    void clearAnswers() {
        questionDrafts.clear();
        secretQuestionDrafts.clear();
    }

    View questionCard(ChatRows.Row row, String threadId) {
        JSONObject request = row.data;
        RemoteApi client = host.api();
        int epoch = host.generation();

        LinearLayout card = ui.vertical();
        card.setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(14));
        card.setBackground(ui.cardSurface(35, 35, 35, 18));

        LinearLayout heading = new LinearLayout(activity);
        heading.setGravity(Gravity.CENTER_VERTICAL);
        heading.addView(ui.text("需要你的回复", 13, ui.muted), new LinearLayout.LayoutParams(0, -2, 1));
        if ("async".equals(request.optString("kind"))) {
            TextView hide = ui.text("暂不回复", 12, ui.muted);
            hide.setTextIsSelectable(false);
            hide.setPadding(ui.dp(12), ui.dp(12), 0, ui.dp(12));
            heading.addView(hide);
            hide.setOnClickListener(v -> {
                Set<String> keys = new LinkedHashSet<>(
                    activity.getSharedPreferences("dismissedQuestions", Context.MODE_PRIVATE)
                        .getStringSet("keys", Collections.emptySet())
                );
                keys.add(dismissalKey(request));
                while (keys.size() > 300) keys.remove(keys.iterator().next());
                activity.getSharedPreferences("dismissedQuestions", Context.MODE_PRIVATE)
                    .edit().putStringSet("keys", keys).apply();
                host.onQuestionDismissed();
            });
        }
        card.addView(heading);

        JSONArray questions = request.optJSONArray("questions");
        Map<String, Supplier<String>> answers = new LinkedHashMap<>();
        if (questions != null) {
            for (int i = 0; i < questions.length(); i++) {
                JSONObject q = questions.optJSONObject(i);
                String id = q.optString("id");
                String draftKey = dismissalKey(request) + ":" + id;
                card.addView(ui.text((questions.length() > 1 ? (i + 1) + " / " + questions.length() + "  " : "") + q.optString("title"), 16, ui.foreground));

                RadioGroup choices = new RadioGroup(activity);
                JSONArray options = q.optJSONArray("options");
                EditText custom = new EditText(activity);
                custom.setTextColor(ui.foreground);
                custom.setHintTextColor(ui.muted);
                custom.setTextSize(15);
                custom.setHint(options != null && options.length() > 0 ? "其他，请填写" : "输入回答");
                custom.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
                if (q.optBoolean("isSecret")) {
                    custom.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
                }
                custom.setTag(row.key);
                custom.setFocusable(true);
                custom.setFocusableInTouchMode(true);

                Map<Integer, String> values = new HashMap<>();
                Map<String, String> draftMap = q.optBoolean("isSecret") ? secretQuestionDrafts : questionDrafts;
                String saved = draftMap.getOrDefault(draftKey, "");
                int selected = -1;
                if (options != null) {
                    for (int j = 0; j < options.length(); j++) {
                        JSONObject option = options.optJSONObject(j);
                        RadioButton choice = new RadioButton(activity);
                        int viewId = View.generateViewId();
                        choice.setId(viewId);
                        String label = option.optString("label");
                        String desc = option.optString("description");
                        choice.setText(label + (desc.isEmpty() ? "" : "\n" + desc));
                        choice.setTextColor(ui.foreground);
                        choice.setTextSize(14);
                        choice.setPadding(0, ui.dp(8), 0, ui.dp(8));
                        values.put(viewId, label);
                        choices.addView(choice);
                        if (label.equals(saved) || (j == 0 && saved.isEmpty())) selected = viewId;
                    }
                }
                choices.check(selected);
                card.addView(choices);

                boolean free = values.isEmpty() || q.optBoolean("isOther");
                if (free) {
                    if (selected < 0) custom.setText(saved);
                    card.addView(custom);
                }
                choices.setOnCheckedChangeListener((g, checked) -> {
                    if (checked != -1) {
                        custom.setText("");
                        if (!q.optBoolean("isSecret")) questionDrafts.put(draftKey, values.get(checked));
                    }
                });
                custom.addTextChangedListener(new TextWatcher() {
                    @Override public void beforeTextChanged(CharSequence t, int a, int c, int f) {}
                    @Override public void onTextChanged(CharSequence t, int a, int before, int count) {
                        if (t.length() > 0) choices.clearCheck();
                        draftMap.put(draftKey, t.toString());
                    }
                    @Override public void afterTextChanged(Editable e) {}
                });
                answers.put(id, () -> choices.getCheckedRadioButtonId() != -1
                    ? values.get(choices.getCheckedRadioButtonId())
                    : custom.getText().toString());
            }
        }

        Button submit = ui.button(request.optBoolean("submitting") ? "已提交 · 等待电脑确认" : "提交回答");
        submit.setEnabled(!request.optBoolean("submitting"));
        submit.setOnClickListener(v -> {
            if (host.isSending()) {
                ui.toast("正在提交，请稍候");
                return;
            }
            if (client != host.api() || epoch != host.generation() || !host.canRespond(threadId, "questions", request)) {
                ui.toast("问题暂不可提交，请刷新后确认");
                return;
            }
            try {
                JSONObject response = new JSONObject();
                for (Map.Entry<String, Supplier<String>> entry : answers.entrySet()) {
                    String value = entry.getValue().get();
                    if (value == null || value.trim().isEmpty()) {
                        ui.toast("请回答全部问题");
                        return;
                    }
                    response.put(entry.getKey(), new JSONObject().put("answers", new JSONArray().put(value)));
                }
                submit.setEnabled(false);
                host.sendCommand(new JSONObject()
                    .put("op", "answer")
                    .put("threadId", threadId)
                    .put("requestId", request.get("id"))
                    .put("turnId", request.get("turnId"))
                    .put("answers", response));
            } catch (Exception e) {
                submit.setEnabled(true);
                ui.toast(ui.error(e));
            }
        });
        card.addView(submit);
        return card;
    }

    void reviewApproval(JSONObject approval, String threadId) {
        RemoteApi client = host.api();
        int epoch = host.generation();
        if (client == null || !threadId.equals(host.selectedThreadId())) return;
        try {
            String details = "命令：\n" + approval.optString("command", "")
                + "\n\n目录：" + approval.optString("cwd", "")
                + "\n\n原因：" + approval.optString("reason", "");
            if ("file".equals(approval.optString("kind"))) {
                details = "文件变更：\n" + approval.getJSONArray("changes").toString(2);
            }
            TextView content = ui.text(details, 14, ui.foreground);
            content.setTypeface(Typeface.MONOSPACE);
            content.setPadding(ui.dp(20), ui.dp(10), ui.dp(20), ui.dp(10));
            ScrollView detailsScroll = new ScrollView(activity);
            detailsScroll.addView(content);

            AlertDialog.Builder dialog = new AlertDialog.Builder(activity)
                .setTitle("桌面请求审批")
                .setView(detailsScroll)
                .setNeutralButton("稍后处理", null);

            JSONArray decisions = approval.getJSONArray("decisions");
            boolean hasDecline = decisions.toString().contains("\"decline\"");
            for (int i = 0; i < decisions.length(); i++) {
                String decision = decisions.getString(i);
                DialogInterface.OnClickListener action = (d, w) -> {
                    if (client != host.api() || epoch != host.generation() || !host.canRespond(threadId, "approvals", approval)) {
                        ui.toast("审批暂不可提交，请刷新后确认");
                        return;
                    }
                    try {
                        host.sendCommand(new JSONObject()
                            .put("op", "approve")
                            .put("threadId", threadId)
                            .put("turnId", approval.optString("turnId"))
                            .put("requestId", approval.get("id"))
                            .put("decision", decision));
                    } catch (Exception e) {
                        ui.toast(ui.error(e));
                    }
                };
                if ("accept".equals(decision)) dialog.setPositiveButton("允许一次", action);
                else if ("cancel".equals(decision)) {
                    if (hasDecline) dialog.setNeutralButton("取消任务", action);
                    else dialog.setNegativeButton("取消任务", action);
                } else if ("decline".equals(decision)) {
                    dialog.setNegativeButton("拒绝", action);
                }
            }
            ui.showChatDialog(dialog);
        } catch (Exception e) {
            ui.toast(ui.error(e));
        }
    }
}
