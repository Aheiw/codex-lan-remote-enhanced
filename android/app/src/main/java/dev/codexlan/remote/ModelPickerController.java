package dev.codexlan.remote;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.Gravity;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;
import java.net.URLEncoder;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.function.BiConsumer;
import org.json.JSONArray;
import org.json.JSONObject;

/** Owns model discovery cache, effort slider popup, and model catalog picker. */
final class ModelPickerController {
    interface Host {
        RemoteApi api();
        int generation();
        JSONObject currentState();
        JSONObject currentThread();
        String selectedThreadId();
        boolean isSending();
        TextView anchor();
        void sendCommand(JSONObject payload, Runnable confirmed, Runnable failed);
    }

    private static final class ModelLoad {
        final RemoteApi client;
        final int epoch;

        ModelLoad(RemoteApi client, int epoch) {
            this.client = client;
            this.epoch = epoch;
        }
    }

    private enum PopupKind { EFFORT, PICKER, UNAVAILABLE }

    private final Activity activity;
    private final UiKit ui;
    private final ExecutorService worker;
    private final Host host;

    private final Map<String, JSONObject> modelCache = new LinkedHashMap<>();
    private final Map<String, Long> modelCacheAt = new HashMap<>();
    private final Map<String, ModelLoad> modelLoading = new HashMap<>();
    private String catalogComputer = "";
    private JSONArray catalog;
    private long catalogAt;
    private String modelOpenWanted = "";
    private PopupWindow modelPopup;
    private PopupKind popupKind;
    private String popupThreadId = "";
    private RemoteApi popupClient;
    private int popupEpoch;
    private JSONObject popupSettings;
    private JSONArray popupModels;

    ModelPickerController(Activity activity, UiKit ui, ExecutorService worker, Host host) {
        this.activity = activity;
        this.ui = ui;
        this.worker = worker;
        this.host = host;
    }

    private static String cacheKey(RemoteApi client, String threadId) {
        return client.fingerprint + ":" + threadId;
    }

    void dismiss() {
        if (modelPopup != null) {
            modelPopup.dismiss();
            modelPopup = null;
        }
        popupKind = null;
        popupThreadId = "";
        popupClient = null;
        popupEpoch = 0;
        popupSettings = null;
        popupModels = null;
    }

    void onStop() {
        modelOpenWanted = "";
        modelLoading.clear();
        dismiss();
    }

    void onModelUpdated(RemoteApi client, String threadId, JSONObject payload) {
        JSONObject cached = modelCache.get(cacheKey(client, threadId));
        if (cached == null) return;
        try {
            JSONObject prior = cached.optJSONObject("current");
            String fallbackTier = prior == null ? "default" : prior.optString("serviceTier", "default");
            JSONObject current = prior == null ? new JSONObject() : new JSONObject(prior.toString());
            if (payload.has("model")) current.put("model", payload.optString("model"));
            if (payload.has("effort")) current.put("effort", payload.optString("effort"));
            current.put("serviceTier", payload.optString("serviceTier", fallbackTier));
            cached.put("current", current);
            refreshOpenPopup(cached, threadId, client, host.generation());
        } catch (Exception ignored) {}
    }

    void openDialog() {
        if (!host.isSending()) loadModels(true);
    }

    void loadModels(boolean open) {
        boolean requestedByUser = open;
        RemoteApi client = host.api();
        JSONObject thread = host.currentThread();
        JSONObject state = host.currentState();
        TextView modelChoice = host.anchor();
        syncOpenPopup(client, thread, host.generation());
        if (client == null || thread == null || state == null || !state.optBoolean("online") || !thread.optBoolean("ready")) {
            if (open) ui.toast("连接电脑并等待聊天就绪后选择模型");
            return;
        }
        String threadId = thread.optString("id");
        String key = cacheKey(client, threadId);
        int epoch = host.generation();

        JSONObject cached = modelCache.get(key);
        if (catalog != null && client.fingerprint.equals(catalogComputer) && catalogAt > modelCacheAt.getOrDefault(key, -1L)
                && SystemClock.uptimeMillis() - catalogAt < 60000 && !thread.optString("model").isEmpty()) {
            try {
                // The desktop catalog is shared, but settings always belong to this thread.
                cached = new JSONObject().put("models", catalog).put("current", ModelPresentation.currentSettings(null, thread));
                rememberModels(key, cached, catalogAt);
            } catch (Exception ignored) {}
        }
        if (cached != null && !thread.optString("model").isEmpty()) {
            try {
                cached.put("current", ModelPresentation.currentSettings(cached.optJSONObject("current"), thread));
            } catch (Exception ignored) {}
        }
        if (!open && cached != null) refreshOpenPopup(cached, threadId, client, epoch);
        boolean cachedModelMatches = cached != null
            && ModelPresentation.currentModel(cached.optJSONArray("models"), cached.optJSONObject("current")) != null;
        if (open && cachedModelMatches) {
            modelOpenWanted = "";
            if (modelChoice != null) modelChoice.setAlpha(1);
            showModelMenu(cached.optJSONArray("models"), cached.optJSONObject("current"), threadId, client, epoch);
            open = false;
        }
        if (open) {
            modelOpenWanted = key;
            if (modelChoice != null) modelChoice.setAlpha(.6f);
        }
        ModelLoad prior = modelLoading.get(key);
        if (prior != null && prior.client == client && prior.epoch == epoch) return;
        long age = SystemClock.uptimeMillis() - modelCacheAt.getOrDefault(key, 0L);
        if (!requestedByUser && modelCacheAt.containsKey(key) && age < (cached == null ? 15000 : 60000)) return;

        ModelLoad request = new ModelLoad(client, epoch);
        modelLoading.put(key, request);
        worker.execute(() -> {
            try {
                JSONObject result = client.probe("/v1/models?threadId=" + URLEncoder.encode(threadId, "UTF-8"), 6500);
                activity.runOnUiThread(() -> {
                    if (!modelLoading.remove(key, request)) return;
                    if (activity.isDestroyed() || client != host.api() || epoch != host.generation()) return;
                    JSONArray models = result.optJSONArray("models");
                    if (models == null || models.length() == 0) {
                        if (key.equals(modelOpenWanted)) {
                            modelOpenWanted = "";
                            if (modelChoice != null) modelChoice.setAlpha(1);
                            ui.toast("电脑未提供可选模型");
                        }
                        return;
                    }
                    JSONObject activeThread = host.currentThread();
                    if (threadId.equals(host.selectedThreadId()) && activeThread != null
                            && threadId.equals(activeThread.optString("id"))) {
                        try {
                            result.put("current", ModelPresentation.currentSettings(result.optJSONObject("current"), activeThread));
                        } catch (Exception ignored) {}
                    }
                    catalogComputer = client.fingerprint;
                    catalog = models;
                    catalogAt = SystemClock.uptimeMillis();
                    rememberModels(key, result, catalogAt);
                    if (key.equals(modelOpenWanted)) {
                        modelOpenWanted = "";
                        if (modelChoice != null) modelChoice.setAlpha(1);
                        if (threadId.equals(host.selectedThreadId())) {
                            showModelMenu(models, result.optJSONObject("current"), threadId, client, epoch);
                        }
                    } else if (threadId.equals(host.selectedThreadId())) {
                        refreshOpenPopup(result, threadId, client, epoch);
                    }
                });
            } catch (Exception e) {
                activity.runOnUiThread(() -> {
                    if (!modelLoading.remove(key, request)) return;
                    if (activity.isDestroyed() || client != host.api() || epoch != host.generation()) return;
                    modelCacheAt.put(key, SystemClock.uptimeMillis());
                    if (key.equals(modelOpenWanted)) {
                        modelOpenWanted = "";
                        if (modelChoice != null) modelChoice.setAlpha(1);
                        ui.toast("读取模型失败：" + ui.error(e));
                    }
                });
            }
        });
    }

    private void rememberModels(String key, JSONObject result, long timestamp) {
        if (modelCache.size() >= 24 && !modelCache.containsKey(key)) {
            String oldest = modelCache.keySet().iterator().next();
            modelCache.remove(oldest);
            modelCacheAt.remove(oldest);
        }
        modelCache.put(key, result);
        modelCacheAt.put(key, timestamp);
    }

    private void refreshOpenPopup(JSONObject cached, String threadId, RemoteApi client, int epoch) {
        if (modelPopup == null || !modelPopup.isShowing()) return;
        if (!threadId.equals(popupThreadId) || popupClient != client || popupEpoch != epoch) {
            dismiss();
            return;
        }
        JSONObject current = cached.optJSONObject("current");
        JSONArray models = cached.optJSONArray("models");
        if (ModelPresentation.sameSettings(popupSettings, current)
                && ModelPresentation.sameCatalog(popupModels, models)) {
            popupModels = models;
            return;
        }
        switch (popupKind == null ? PopupKind.UNAVAILABLE : popupKind) {
            case EFFORT:
            case UNAVAILABLE:
                showModelMenu(cached.optJSONArray("models"), current, threadId, client, epoch);
                break;
            case PICKER:
                showModelPicker(cached.optJSONArray("models"), current, threadId, client, epoch);
                break;
        }
    }

    private void syncOpenPopup(RemoteApi client, JSONObject thread, int epoch) {
        if (modelPopup == null || !modelPopup.isShowing()) return;
        if (client == null || thread == null || !thread.optBoolean("ready")
                || client != popupClient || epoch != popupEpoch
                || !popupThreadId.equals(thread.optString("id"))
                || !popupThreadId.equals(host.selectedThreadId())) {
            dismiss();
            return;
        }
        JSONObject cached = modelCache.get(cacheKey(client, popupThreadId));
        if (cached == null || thread.optString("model").trim().isEmpty()) {
            dismiss();
            return;
        }
        try {
            cached.put("current", ModelPresentation.currentSettings(cached.optJSONObject("current"), thread));
        } catch (Exception ignored) {}
        refreshOpenPopup(cached, popupThreadId, client, epoch);
    }

    private boolean contextValid(String threadId, RemoteApi client, int epoch) {
        JSONObject state = host.currentState();
        JSONObject thread = host.currentThread();
        return !activity.isDestroyed()
            && client == host.api()
            && epoch == host.generation()
            && threadId.equals(host.selectedThreadId())
            && state != null
            && state.optBoolean("online")
            && thread != null
            && thread.optBoolean("ready");
    }

    private void applyModel(JSONObject model, String effort, String threadId, RemoteApi client, int epoch) {
        if (!contextValid(threadId, client, epoch)) {
            ui.toast("聊天或连接已变化，请重新打开模型设置");
            return;
        }
        if (host.isSending()) {
            ui.toast("正在提交，请稍候");
            return;
        }
        try {
            host.sendCommand(new JSONObject().put("op", "model").put("model", model.getString("model")).put("effort", effort), null, null);
        } catch (Exception e) {
            ui.toast(ui.error(e));
        }
    }

    private void showModelMenu(JSONArray models, JSONObject supplied, String threadId, RemoteApi client, int epoch) {
        TextView anchor = host.anchor();
        if (anchor == null || models == null || models.length() == 0) return;

        JSONObject selected = ModelPresentation.currentModel(models, supplied);
        if (selected == null) {
            showUnavailableModel(models, supplied, threadId, client, epoch);
            return;
        }
        final JSONObject model = selected;
        final JSONObject current = supplied == null ? new JSONObject() : supplied;
        JSONArray available = model.optJSONArray("efforts");
        if (available == null || available.length() == 0) {
            ui.toast("此模型未提供思考强度");
            return;
        }
        final JSONArray efforts = ModelPresentation.sliderEfforts(available, current.optString("effort"), model.optString("defaultEffort"));
        String effort = current.optString("effort", model.optString("defaultEffort"));
        int initial = 0;
        for (int i = 0; i < efforts.length(); i++) {
            if (efforts.optString(i).equals(effort)) initial = i;
        }

        dismiss();
        LinearLayout panel = ui.vertical();
        panel.setPadding(ui.dp(12), ui.dp(6), ui.dp(12), ui.dp(8));
        GradientDrawable background = ui.rounded(ui.palette.dark ? 0xff29292c : Color.WHITE, 20);
        background.setStroke(Math.max(1, ui.dp(1)), ui.palette.dark ? 0xff444449 : 0xffe6e6e9);
        panel.setBackground(background);

        LinearLayout heading = new LinearLayout(activity);
        heading.setGravity(Gravity.CENTER_VERTICAL);
        JSONObject fastOption = null;
        JSONArray tiers = model.optJSONArray("serviceTiers");
        if (tiers != null) {
            for (int i = 0; i < tiers.length(); i++) {
                if ("priority".equals(tiers.optJSONObject(i).optString("id"))) {
                    fastOption = tiers.optJSONObject(i);
                }
            }
        }
        final JSONObject fastTier = fastOption;
        final boolean[] fast = {"priority".equals(current.optString("serviceTier"))};
        final boolean[] pending = {false};
        final int[] confirmed = {initial};

        ImageView lightning = new ImageView(activity);
        lightning.setPadding(ui.dp(8), ui.dp(8), ui.dp(8), ui.dp(8));
        heading.addView(lightning, new LinearLayout.LayoutParams(ui.dp(34), ui.dp(34)));
        lightning.setEnabled(fastTier != null);

        TextView strength = ui.text(ModelPresentation.effort(efforts.optString(initial)), 16, ui.surface(65, 137, 251));
        strength.setGravity(Gravity.CENTER);
        strength.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
        strength.setTextIsSelectable(false);
        strength.setPadding(0, 0, 0, 0);
        heading.addView(strength, new LinearLayout.LayoutParams(0, ui.dp(34), 1));

        ImageView reset = new ImageView(activity);
        reset.setImageDrawable(new UiIcon("reset", ui.muted));
        reset.setPadding(ui.dp(8), ui.dp(8), ui.dp(8), ui.dp(8));
        reset.setContentDescription("恢复默认推理强度");
        heading.addView(reset, new LinearLayout.LayoutParams(ui.dp(34), ui.dp(34)));
        panel.addView(heading);

        String displayName = ModelPresentation.compactName(model.optString("displayName", model.optString("model")));
        TextView modelName = ui.text(displayName + "  ›", 14, ui.palette.dark ? 0xffd3d5db : 0xff51565f);
        modelName.setGravity(Gravity.CENTER);
        modelName.setPadding(0, 0, 0, 0);
        modelName.setTextIsSelectable(false);
        modelName.setSingleLine(true);
        modelName.setEllipsize(TextUtils.TruncateAt.END);
        modelName.setContentDescription("选择模型");
        panel.addView(modelName, new LinearLayout.LayoutParams(-1, ui.dp(30)));

        final EffortSlider[] sliderView = {null};
        Runnable style = () -> {
            int progress = sliderView[0] == null ? confirmed[0] : sliderView[0].getProgress();
            String selectedEffort = efforts.optString(progress);
            int accent = PowerLabel.effortColor(selectedEffort, ui.palette.dark);
            strength.setText(ModelPresentation.effort(selectedEffort));
            strength.setTextColor(accent);
            lightning.setImageDrawable(new UiIcon(
                fast[0] ? "bolt-filled" : "bolt",
                fast[0] ? accent : ui.muted
            ));
            lightning.setBackground(ui.rounded(fast[0] ? ui.surface(59, 59, 59) : Color.TRANSPARENT, 10));
            lightning.setAlpha(fastTier == null ? .35f : pending[0] ? .55f : 1f);
            lightning.setContentDescription(fastTier == null
                ? "此模型未提供快速模式"
                : fast[0] ? "快速模式已开启，点按切换标准模式，用量更多" : "标准模式，点按启用快速模式，用量更多");
            if (sliderView[0] != null) sliderView[0].style(selectedEffort, fast[0]);
        };

        BiConsumer<Integer, String> submit = (index, tier) -> {
            if (pending[0] || host.isSending() || !contextValid(threadId, client, epoch)) {
                sliderView[0].setProgress(confirmed[0]);
                return;
            }
            try {
                JSONObject payload = new JSONObject()
                    .put("op", "model")
                    .put("threadId", threadId)
                    .put("model", model.getString("model"))
                    .put("effort", efforts.optString(index));
                if (tier != null) payload.put("serviceTier", tier);
                pending[0] = true;
                sliderView[0].setEnabled(false);
                lightning.setEnabled(false);
                reset.setEnabled(false);
                modelName.setEnabled(false);
                style.run();

                Runnable enable = () -> {
                    pending[0] = false;
                    sliderView[0].setEnabled(efforts.length() > 1);
                    lightning.setEnabled(fastTier != null);
                    reset.setEnabled(true);
                    modelName.setEnabled(true);
                    style.run();
                };

                host.sendCommand(
                    payload,
                    () -> {
                        confirmed[0] = index;
                        if (tier != null) fast[0] = "priority".equals(tier);
                        try {
                            current.put("model", model.getString("model"))
                                .put("effort", efforts.optString(index))
                                .put("serviceTier", fast[0] ? "priority" : "default");
                        } catch (Exception ignored) {}
                        enable.run();
                    },
                    () -> {
                        sliderView[0].setProgress(confirmed[0]);
                        enable.run();
                    }
                );
            } catch (Exception e) {
                ui.toast(ui.error(e));
            }
        };

        boolean hasPersistent = "persistent".equals(efforts.optString(efforts.length() - 1));
        EffortSlider slider = new EffortSlider(activity, efforts.length(), initial, hasPersistent, new EffortSlider.Listener() {
            @Override public void preview(int index) {
                style.run();
            }

            @Override public void commit(int index) {
                if (index != confirmed[0]) submit.accept(index, null);
            }
        });
        sliderView[0] = slider;
        panel.addView(slider, new LinearLayout.LayoutParams(-1, ui.dp(46)));
        style.run();

        lightning.setOnClickListener(v -> {
            if (fastTier != null) submit.accept(confirmed[0], fast[0] ? "default" : "priority");
        });
        reset.setOnClickListener(v -> {
            String defaultEffort = model.optString("defaultEffort");
            for (int i = 0; i < efforts.length(); i++) {
                if (efforts.optString(i).equals(defaultEffort)) {
                    slider.setProgress(i);
                    if (i != confirmed[0]) submit.accept(i, null);
                    return;
                }
            }
        });
        modelName.setOnClickListener(v -> {
            dismiss();
            showModelPicker(models, current, threadId, client, epoch);
        });
        modelPopup = AnchoredMenu.show(activity, anchor, panel, ui.dp(320), false);
        rememberPopup(PopupKind.EFFORT, threadId, client, epoch, current, models);
    }

    private void showUnavailableModel(JSONArray models, JSONObject current, String threadId, RemoteApi client, int epoch) {
        TextView anchor = host.anchor();
        if (anchor == null) return;
        String currentName = ModelPresentation.compactName(current == null ? "" : current.optString("model"));
        if (currentName.isEmpty()) currentName = "未知模型";

        dismiss();
        LinearLayout panel = ui.vertical();
        panel.setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12));
        panel.setBackground(ui.cardSurface(42, 42, 42, 22));

        TextView name = ui.text(currentName, 15, ui.foreground);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        name.setTextIsSelectable(false);
        panel.addView(name, new LinearLayout.LayoutParams(-1, ui.dp(30)));

        TextView status = ui.text("当前模型不在电脑可用列表中", 12, ui.muted);
        status.setTextIsSelectable(false);
        panel.addView(status, new LinearLayout.LayoutParams(-1, ui.dp(24)));

        TextView choose = ui.text("选择可用模型  ›", 14, ui.accent);
        choose.setGravity(Gravity.CENTER_VERTICAL);
        choose.setTextIsSelectable(false);
        choose.setContentDescription("选择电脑提供的模型");
        panel.addView(choose, new LinearLayout.LayoutParams(-1, ui.dp(34)));
        choose.setOnClickListener(v -> {
            if (!contextValid(threadId, client, epoch)) {
                ui.toast("聊天或连接已变化，请重新打开模型设置");
                return;
            }
            dismiss();
            showModelPicker(models, current == null ? new JSONObject() : current, threadId, client, epoch);
        });
        modelPopup = AnchoredMenu.show(activity, anchor, panel, ui.dp(320), false);
        rememberPopup(PopupKind.UNAVAILABLE, threadId, client, epoch, current, models);
    }

    private void showModelPicker(JSONArray models, JSONObject current, String threadId, RemoteApi client, int epoch) {
        TextView anchor = host.anchor();
        if (anchor == null) return;
        final PopupWindow[] menu = {null};
        LinearLayout panel = ui.vertical();
        panel.setPadding(ui.dp(14), ui.dp(10), ui.dp(14), ui.dp(12));
        panel.setBackground(ui.cardSurface(42, 42, 42, 22));

        TextView title = ui.text("选择模型", 13, ui.muted);
        title.setTextIsSelectable(false);
        panel.addView(title);
        TextView group = ui.text("默认", 15, ui.foreground);
        group.setTextIsSelectable(false);
        group.setPadding(0, ui.dp(6), 0, 0);
        panel.addView(group);
        TextView subtitle = ui.text("推荐模型集", 13, ui.muted);
        subtitle.setTextIsSelectable(false);
        subtitle.setPadding(0, ui.dp(2), 0, ui.dp(8));
        panel.addView(subtitle);

        ScrollView options = new ScrollView(activity);
        LinearLayout rows = ui.vertical();
        options.addView(rows);

        for (int i = 0; i < models.length(); i++) {
            JSONObject model = models.optJSONObject(i);
            boolean selected = current != null && model.optString("model").equals(current.optString("model"));
            LinearLayout row = new LinearLayout(activity);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(ui.dp(8), 0, ui.dp(8), 0);
            if (selected) row.setBackground(ui.rounded(ui.surface(54, 54, 56), 10));

            TextView name = ui.text(ModelPresentation.name(model.optString("displayName", model.optString("model"))), 15, ui.foreground);
            name.setTextIsSelectable(false);
            row.addView(name, new LinearLayout.LayoutParams(0, ui.dp(40), 1));

            TextView check = ui.text(selected ? "✓" : "", 17, ui.accent);
            check.setTextIsSelectable(false);
            check.setGravity(Gravity.CENTER);
            row.addView(check, new LinearLayout.LayoutParams(ui.dp(24), ui.dp(40)));
            row.setContentDescription("选择模型 " + name.getText() + (selected ? "，当前模型" : ""));

            row.setOnClickListener(v -> {
                menu[0].dismiss();
                if (selected) showModelMenu(models, current, threadId, client, epoch);
                else applyModel(model, model.optString("defaultEffort"), threadId, client, epoch);
            });
            rows.addView(row);
        }

        int maxListHeight = (int) (activity.getResources().getDisplayMetrics().heightPixels * .55);
        panel.addView(options, new LinearLayout.LayoutParams(-1, Math.min(ui.dp(models.length() * 40), maxListHeight)));
        menu[0] = AnchoredMenu.show(activity, anchor, panel, ui.dp(320), false);
        modelPopup = menu[0];
        rememberPopup(PopupKind.PICKER, threadId, client, epoch, current, models);
    }

    private void rememberPopup(PopupKind kind, String threadId, RemoteApi client, int epoch, JSONObject settings, JSONArray models) {
        popupKind = kind;
        popupThreadId = threadId;
        popupClient = client;
        popupEpoch = epoch;
        popupModels = models;
        popupSettings = settings == null ? new JSONObject() : ModelPresentation.currentSettings(settings, null);
    }
}
