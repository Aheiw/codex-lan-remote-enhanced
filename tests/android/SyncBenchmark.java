package dev.codexlan.remote;

import java.util.Arrays;
import java.util.List;
import java.io.DataInputStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import org.json.JSONArray;
import org.json.JSONObject;

/** Run with JDK 17, android-json and the app's compiled debug classes. */
public final class SyncBenchmark {
    interface Operation { int run() throws Exception; }

    static void measure(String name, int count, int expected, Operation operation) throws Exception {
        var memory = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        long[] samples = new long[7];
        long[] allocated = new long[7];
        for (int pass = -4; pass < samples.length; pass++) {
            long before = memory.getCurrentThreadAllocatedBytes();
            long start = System.nanoTime();
            for (int i = 0; i < count; i++) {
                if (operation.run() != expected) throw new AssertionError(name);
            }
            if (pass >= 0) samples[pass] = (System.nanoTime() - start) / count;
            if (pass >= 0) allocated[pass] = (memory.getCurrentThreadAllocatedBytes() - before) / count;
        }
        Arrays.sort(samples);
        Arrays.sort(allocated);
        System.out.printf("%s: %.5f ms/op, %d B/op (medians)%n", name, samples[3] / 1e6, allocated[3]);
    }

    private static void costs() throws Exception {
        for (int lines : new int[]{8, 350, 5000}) {
            String text = "example text\n".repeat(lines) + "\u540c\u6b65";
            byte[] plain = turn(0, true, text).toString().getBytes(StandardCharsets.UTF_8);
            var bytes = new java.io.ByteArrayOutputStream();
            try (var gzip = new java.util.zip.GZIPOutputStream(bytes)) { gzip.write(plain); }
            byte[] wire = java.nio.ByteBuffer.allocate(bytes.size() + 4).putInt(bytes.size()).put(bytes.toByteArray()).array();
            measure("decode/" + plain.length, lines > 350 ? 100 : 1500, 1, () -> {
                JSONObject result = RemoteApi.readFrame(new DataInputStream(new java.io.ByteArrayInputStream(wire)));
                return text.equals(result.getJSONArray("timeline").getJSONObject(3).getString("text")) ? 1 : 0;
            });
        }
        for (String name : new String[]{"report.html", "同步测试".repeat(60) + ".html"}) {
            String expected = ChatFiles.previewName("draft", name);
            measure("preview name/" + name.length(), 1000, 1,
                () -> expected.equals(ChatFiles.previewName("draft", name)) ? 1 : 0);
        }
        history("50", false);
        history("mixed", true);
    }

    private static void history(String name, boolean mixed) throws Exception {
        String body = "example text\n".repeat(350);
        JSONArray turns = new JSONArray();
        for (int i = 0; i < 50; i++) {
            String text = mixed ? mixedBody(i) : body + i;
            turns.put(turn(i, false, text).put("agentMessages", new JSONArray().put(text)));
        }
        JSONObject state = new JSONObject().put("threads", new JSONArray().put(new JSONObject().put("id", "chat").put("turns", turns)));
        String snapshot = state.toString();
        measure("history JSON/" + name, 10, snapshot.length(), () -> state.toString().length());
        // Synthetic, in memory only: no Android keystore, storage or user data.
        byte[] plain = snapshot.getBytes(StandardCharsets.UTF_8);
        HistoryEnvelope.KeyCodec codec = byte[]::clone;
        byte[] sealed = HistoryEnvelope.seal(plain, codec);
        if (!Arrays.equals(plain, HistoryEnvelope.open(sealed, codec))) throw new AssertionError("history round trip");
        System.out.printf("history bytes/%s: %d plain, %d sealed%n", name, plain.length, sealed.length);
        measure("history seal/" + name, 10, sealed.length, () -> HistoryEnvelope.seal(plain, codec).length);
        measure("history open/" + name, 10, plain.length, () -> HistoryEnvelope.open(sealed, codec).length);
    }

    private static String mixedBody(int turn) {
        StringBuilder body = new StringBuilder();
        for (int i = turn * 180; i < (turn + 1) * 180; i++) body.append("第 " + i + " 段: sample " + i * 1009 + ", 行号 " + i * 73 + "\n");
        return body.toString();
    }

    private static JSONObject turn(int index, boolean live, String text) throws Exception {
        JSONArray timeline = new JSONArray()
            .put(new JSONObject().put("type", "user").put("id", "u").put("text", "Question " + index))
            .put(new JSONObject().put("type", "reasoningSummary").put("id", "s").put("text", "Checking"))
            .put(new JSONObject().put("type", "tool").put("id", "t").put("status", "completed"))
            .put(new JSONObject().put("type", "message").put("id", "a").put("text", text));
        return new JSONObject().put("id", "t" + index).put("status", live ? "inProgress" : "completed")
            .put("timeline", timeline);
    }

    private static void stream(int size, ChatRows.History history) throws Exception {
        String body = "example text\n".repeat(350);
        JSONArray turns = new JSONArray();
        for (int i = 0; i < size; i++) turns.put(turn(i, i == size - 1, body + i));
        JSONObject chat = new JSONObject().put("id", "chat").put("ready", true).put("activeTurnId", "t" + (size - 1));
        JSONObject initial = new JSONObject().put("version", 0)
            .put("threads", new JSONArray().put(MobileState.copyFields(chat).put("turns", turns)));
        measure("stream to rows/" + size + (history == null ? " uncached" : " cached"), size == 1 ? 300 : 15, 5 * size, new Operation() {
            final SentMessages sent = new SentMessages();
            JSONObject state = initial;
            int revision;
            public int run() throws Exception {
                String text = body + ++revision;
                JSONObject update = MobileState.copyFields(chat).put("turns", new JSONArray().put(turn(size - 1, true, text)));
                state = MobileState.merge(state, new JSONObject().put("sync", "delta").put("baseVersion", revision - 1)
                    .put("version", revision).put("threads", new JSONArray().put(update)));
                JSONObject transcript = sent.project(state.getJSONArray("threads").getJSONObject(0));
                List<ChatRows.Row> rows = ProcessRows.prepare(ChatRows.build(transcript, history));
                JSONObject last = rows.get(rows.size() - 1).data;
                if (!text.equals(last.getString("text")) || !last.getBoolean("streaming")) throw new AssertionError("stale reply");
                return rows.size();
            }
        });
    }

    private static void backgroundChats() throws Exception {
        JSONArray threads = new JSONArray(), updates = new JSONArray();
        for (int i = 0; i < 24; i++) {
            JSONArray turns = new JSONArray();
            for (int j = 0; j < 50; j++) turns.put(turn(j, false, "Reply " + j));
            JSONObject row = new JSONObject().put("id", "chat" + i).put("ready", true).put("historyReady", true);
            threads.put(MobileState.copyFields(row).put("turns", turns));
            updates.put(row.put("metadataOnly", i != 0).put("turns", i == 0 ? new JSONArray().put(turn(49, true, "next")) : new JSONArray()));
        }
        JSONObject base = new JSONObject().put("version", 1).put("threads", threads);
        JSONObject delta = new JSONObject().put("sync", "delta").put("baseVersion", 1).put("version", 2).put("threads", updates);
        measure("delta/24 followed chats", 100, 50, () -> {
            JSONArray rows = MobileState.merge(base, delta).getJSONArray("threads");
            if (rows.length() != 24 || !rows.getJSONObject(23).getBoolean("metadataOnly")) throw new AssertionError();
            return rows.getJSONObject(23).getJSONArray("turns").length();
        });
    }

    private static void frames(int size, String scenario) throws Exception {
        DataInputStream input = new DataInputStream(new java.io.BufferedInputStream(System.in));
        ChatRows.History history = new ChatRows.History();
        JSONObject state = null;
        SentMessages sent = new SentMessages();
        String body = "mixed".equals(scenario) ? mixedBody(0) : "example text\n".repeat("long".equals(scenario) ? 5000 : 350);
        String prefix = body + "[file](docs/example.md)\n";
        for (int revision = 0; ; revision++) {
            input.mark(1);
            if (input.read() < 0) return;
            input.reset();
            long start = System.nanoTime();
            JSONObject update = RemoteApi.readFrame(input);
            long decoded = System.nanoTime();
            JSONObject previous = state;
            state = MobileState.merge(previous, update);
            MobileState.Changes changes = MobileState.changes(previous, state);
            long merged = System.nanoTime();
            JSONObject chat = sent.project(state.getJSONArray("threads").getJSONObject(0));
            List<ChatRows.Row> rows = ProcessRows.visible(ProcessRows.prepare(ChatRows.build(chat, history)), java.util.Map.of());
            long rendered = System.nanoTime();
            JSONObject last = rows.get(rows.size() - 1).data;
            if ("multi".equals(scenario)) {
                JSONArray threads = state.getJSONArray("threads");
                JSONObject background = threads.getJSONObject(23);
                JSONArray old = background.getJSONArray("turns");
                if (threads.length() != 24 || old.length() != 50 || !"Reply 49".equals(old.getJSONObject(49).getJSONArray("agentMessages").getString(0))
                    || (revision > 0 && !background.getBoolean("metadataOnly"))) throw new AssertionError("lost background history");
            }
            if ("plans".equals(scenario) && chat.getJSONObject("tasks").getJSONObject("plan").getJSONArray("steps").length() != 40)
                throw new AssertionError("missing progress");
            if (state.getInt("version") != revision || changes.alerts.length() != 0 || changes.turnFinished
                || chat.getJSONArray("turns").length() != size || rows.size() != 3 * size
                || !chat.getJSONArray("turns").getJSONObject(size - 1).getJSONArray("agentMessages").getString(0).equals(last.getString("text"))
                || !last.getBoolean("streaming") || !(prefix + revision).equals(last.getString("text"))
                || ChatRows.linkFiles(last).length() != 1) throw new AssertionError("stale or incomplete frame " + revision);
            System.out.println(revision + " " + (decoded - start) / 1e6 + " " + (merged - decoded) / 1e6 + " " + (rendered - merged) / 1e6);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && "--costs".equals(args[0])) {
            costs();
            return;
        }
        if (args.length == 3 && "--frames".equals(args[0])) {
            frames(Integer.parseInt(args[1]), args[2]);
            return;
        }
        if (args.length == 1 && "--rows".equals(args[0])) {
            for (int size : new int[]{1, 50}) {
                stream(size, null);
                stream(size, new ChatRows.History());
            }
            backgroundChats();
            return;
        }
        for (int size : new int[]{10, 500}) {
            JSONArray types = new JSONArray(), tools = new JSONArray();
            for (int i = 0; i < size; i++) {
                String type = i % 2 == 0 ? "commandExecution" : "fileChange";
                types.put(type);
                tools.put(new JSONObject().put("id", i).put("type", type));
            }
            JSONObject turn = new JSONObject().put("toolResults", tools).put("itemTypes", types);
            measure("legacy timeline/" + size, size == 10 ? 5000 : 50, size, () -> MobileState.timeline(turn).length());
        }
        JSONArray threads = new JSONArray();
        for (int i = 0; i < 300; i++) {
            JSONArray turns = new JSONArray();
            for (int j = 0; j < 50; j++) turns.put(new JSONObject().put("id", "t" + j).put("input", "sample"));
            threads.put(new JSONObject().put("id", "chat" + i).put("ready", true).put("turns", turns));
        }
        JSONObject previous = new JSONObject().put("version", 1).put("threads", threads);
        JSONObject update = new JSONObject().put("id", "chat0").put("ready", true)
            .put("turns", new JSONArray().put(new JSONObject().put("id", "t49").put("input", "changed")));
        JSONObject delta = new JSONObject().put("version", 2).put("sync", "delta").put("baseVersion", 1)
            .put("threads", new JSONArray().put(update));
        measure("delta/300 cached chats", 100, 300, () -> MobileState.merge(previous, delta).getJSONArray("threads").length());
        JSONObject merged = MobileState.merge(previous, delta);
        measure("alerts/300 cached chats", 30, 0, () -> MobileState.changes(previous, merged).alerts.length());
    }
}
