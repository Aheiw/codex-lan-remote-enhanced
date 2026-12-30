package dev.codexlan.remote;

import android.content.Context;
import android.util.AtomicFile;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import org.json.JSONObject;

/** The UI owns edits; one serial queue orders reads and writes across Activity recreation. */
final class TextDrafts {
    private static final Executor IO = Executors.newSingleThreadExecutor();
    interface Store {
        JSONObject read() throws Exception;
        void write(JSONObject values) throws Exception;
    }
    static TextDrafts open(Context context, String computer, Executor ui, Runnable restored, Runnable failed) {
        Context app = context.getApplicationContext();
        return new TextDrafts(computer, new Store() {
            private AtomicFile file;
            private AtomicFile file() throws Exception {
                if (file == null) {
                    File root = app.getNoBackupFilesDir();
                    if (root == null) throw new IOException("无法访问本地草稿目录");
                    File directory = new File(root, "drafts");
                    if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("无法创建本地草稿目录");
                    file = new AtomicFile(new File(directory, Digests.sha256(computer) + ".json"));
                }
                return file;
            }
            public JSONObject read() throws Exception {
                AtomicFile source = file();
                try { return new JSONObject(new String(source.readFully(), StandardCharsets.UTF_8)); }
                catch (FileNotFoundException missing) {
                    if (source.getBaseFile().exists()) throw missing;
                    return new JSONObject();
                }
            }
            public void write(JSONObject values) throws Exception {
                AtomicFile target = file();
                if (values.length() == 0) {
                    target.delete();
                    if (target.getBaseFile().exists()) throw new IOException("无法删除本地草稿");
                    return;
                }
                FileOutputStream output = target.startWrite();
                try {
                    output.write(values.toString().getBytes(StandardCharsets.UTF_8));
                    target.finishWrite(output);
                } catch (Exception failure) {
                    target.failWrite(output);
                    throw failure;
                }
            }
        }, IO, ui, restored, failed);
    }

    final String computer;
    private final Store store;
    private final Executor io, ui;
    private final Runnable restored, failed;
    private final Map<String,String> values = new HashMap<>(), pending = new HashMap<>();
    private final Set<String> removedChats = new HashSet<>();
    // Only the UI thread may read the live editor. Freeze it before switching chats or queuing I/O.
    private String editingId;
    private CharSequence editor;
    private JSONObject saved; // IO thread only
    private boolean loaded, closed;

    TextDrafts(String computer, Store store, Executor io, Executor ui, Runnable restored, Runnable failed) {
        this.computer = computer;
        this.store = store;
        this.io = io;
        this.ui = ui;
        this.restored = restored;
        this.failed = failed;
        retry();
    }

    private void load() throws Exception {
        if (saved != null) return;
        saved = store.read();
        Map<String,String> initial = new HashMap<>();
        java.util.Iterator<?> ids = saved.keys();
        while (ids.hasNext()) {
            if (ids.next() instanceof String id && !id.isEmpty() && saved.opt(id) instanceof String text) {
                initial.put(id, text);
            }
        }
        ui.execute(() -> {
            if (closed) return;
            initial.forEach(values::putIfAbsent);
            loaded = true;
            restored.run();
        });
    }

    void retry() {
        if (closed) return;
        captureEdit();
        // A failed deletion or edit can be the last action before going into the background.
        if (!pending.isEmpty()) {
            flush();
            return;
        }
        io.execute(() -> {
            try { load(); }
            catch (Exception error) { reportFailure(); }
        });
    }

    String get(String id) {
        if (id.equals(editingId)) captureEdit();
        return values.getOrDefault(id, "");
    }

    String snapshotForSend(String id, CharSequence input) {
        // Freeze a pending edit once for the request, autosave and receipt.
        if (id.equals(editingId) && editor == input) return get(id);
        return input.toString();
    }

    void put(String id, CharSequence text) {
        if (closed || id.isEmpty()) return;
        if (!id.equals(editingId)) captureEdit();
        editingId = id;
        editor = text;
    }

    private void captureEdit() {
        if (editor == null) return;
        update(editingId, editor.toString());
        editor = null;
        editingId = null;
    }

    private void update(String id, String text) {
        if (!text.equals(values.put(id, text))) pending.put(id, text);
    }

    boolean canRecall(String id) {
        // Never remove a queued message before we know what its draft contains.
        return !closed && !id.isEmpty() && !removedChats.contains(id)
            && (loaded || id.equals(editingId) || values.containsKey(id));
    }

    boolean recall(String id, String text) {
        if (!canRecall(id) || text.isEmpty()) return false;
        String current = get(id);
        update(id, MobileState.hasDraftText(current) ? text + "\n" + current : text);
        // A late receipt must not snapshot the live editor of a different chat.
        writePending();
        return true;
    }

    void remove(String id) {
        if (closed || id.isEmpty()) return;
        removedChats.add(id);
        clear(id);
    }

    private void clear(String id) {
        // An explicit deletion must also win against a read still in flight.
        put(id, "");
        flush();
    }

    boolean confirmed(String id, String sent) {
        if (id.equals(editingId)) captureEdit();
        if (closed || !sent.equals(values.get(id))) return false;
        clear(id);
        return true;
    }

    void flush() {
        captureEdit();
        writePending();
    }

    private void writePending() {
        if (closed || pending.isEmpty()) return;
        Map<String,String> changes = new HashMap<>(pending);
        pending.clear();
        io.execute(() -> {
            try {
                load();
                for (Map.Entry<String,String> entry : changes.entrySet()) {
                    if (entry.getValue().isEmpty()) saved.remove(entry.getKey());
                    else saved.put(entry.getKey(), entry.getValue());
                }
                store.write(saved);
            } catch (Exception error) {
                ui.execute(() -> {
                    if (closed) return;
                    changes.forEach((id, text) -> pending.putIfAbsent(id, get(id)));
                    failed.run();
                });
            }
        });
    }

    void close(boolean erase) {
        if (closed) return;
        if (!erase) flush();
        closed = true;
        editor = null;
        editingId = null;
        values.clear();
        pending.clear();
        removedChats.clear();
        if (erase) io.execute(() -> {
            try { store.write(new JSONObject()); }
            catch (Exception error) { ui.execute(failed); }
        });
    }

    private void reportFailure() { ui.execute(() -> { if (!closed) failed.run(); }); }
}
