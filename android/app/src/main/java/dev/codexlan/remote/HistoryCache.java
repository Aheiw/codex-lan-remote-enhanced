package dev.codexlan.remote;

import android.content.Context;
import android.util.AtomicFile;
import org.json.JSONObject;
import java.io.File;
import java.io.FileOutputStream;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;

/** Per-computer encrypted, atomic cache; approvals are display-only until online validation. */
final class HistoryCache {
    private static final Object LOCK = new Object();
    private final AtomicFile file;
    HistoryCache(Context context, String fingerprint) throws Exception {
        File directory = new File(context.getFilesDir(), "history");
        if (!directory.exists() && !directory.mkdirs()&&!directory.isDirectory()) throw new Exception("无法创建本地历史目录");
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(fingerprint.getBytes(StandardCharsets.UTF_8));
        StringBuilder name = new StringBuilder(); for (byte value : digest) name.append(String.format("%02x", value));
        file = new AtomicFile(new File(directory, name + ".bin"));
    }
    JSONObject load() throws Exception {
        synchronized (LOCK) {
            try {byte[] bytes=file.readFully();return new JSONObject(new String(HistoryEnvelope.matches(bytes)?HistoryEnvelope.open(bytes,SecureSession::decrypt):SecureSession.decrypt(bytes), StandardCharsets.UTF_8)); }
            catch (java.io.FileNotFoundException missing) { return new JSONObject(); }
        }
    }
    void save(JSONObject value) throws Exception {
        save(value.toString());
    }
    void save(String snapshot) throws Exception {
        synchronized (LOCK) {
            if(snapshot==null)throw new Exception("历史快照尚未完成");
            byte[] encrypted = HistoryEnvelope.seal(snapshot.getBytes(StandardCharsets.UTF_8),SecureSession::encrypt);
            FileOutputStream output = null;
            try { output = file.startWrite(); output.write(encrypted); file.finishWrite(output); }
            catch (Exception error) { if (output != null) file.failWrite(output); throw error; }
        }
    }
    void clear() { synchronized (LOCK) { file.delete(); } }
}
