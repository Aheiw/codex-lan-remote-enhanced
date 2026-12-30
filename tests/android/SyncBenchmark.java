package dev.codexlan.remote;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.io.DataInputStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import org.json.JSONArray;
import org.json.JSONObject;

/** Run with JDK 17, android-json and the app's compiled debug classes. */
public final class SyncBenchmark {
    interface Operation { int run() throws Exception; }
    private static final boolean JSON_REPORT = Boolean.getBoolean("codex.benchmark.json");
    private static final boolean JVM_COUNTERS = JSON_REPORT && Boolean.getBoolean("codex.benchmark.jvm");
    private static final int WARMUP = Integer.getInteger("codex.benchmark.warmup", 4);

    private static JSONArray raw(long[] values) {
        var result = new JSONArray();
        for (long value : values) result.put(value);
        return result;
    }

    static void measure(String name, int count, int expected, Operation operation) throws Exception {
        var memory = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!memory.isThreadAllocatedMemoryEnabled()) throw new IllegalStateException("Thread allocation counters required");
        long[] samples = new long[7];
        long[] allocated = new long[7];
        var collectors = JVM_COUNTERS ? ManagementFactory.getGarbageCollectorMXBeans() : null;
        var compiler = JVM_COUNTERS ? ManagementFactory.getCompilationMXBean() : null;
        long[] gcMillis = JVM_COUNTERS ? new long[samples.length] : null;
        long[] jitMillis = JVM_COUNTERS ? new long[samples.length] : null;
        if (WARMUP < 1) throw new IllegalArgumentException("positive warmup batch count required");
        for (int pass = -WARMUP; pass < samples.length; pass++) {
            // Sample process-wide counters outside both the allocation and latency intervals.
            long gc = 0, jit = 0;
            if (JVM_COUNTERS) {
                for (var collector : collectors) gc += collector.getCollectionTime();
                jit = compiler.getTotalCompilationTime();
            }
            long before = memory.getCurrentThreadAllocatedBytes();
            long start = System.nanoTime();
            for (int i = 0; i < count; i++) {
                if (operation.run() != expected) throw new AssertionError(name);
            }
            if (pass >= 0) samples[pass] = (System.nanoTime() - start) / count;
            if (pass >= 0) allocated[pass] = (memory.getCurrentThreadAllocatedBytes() - before) / count;
            if (JVM_COUNTERS && pass >= 0) {
                for (var collector : collectors) gcMillis[pass] += collector.getCollectionTime();
                gcMillis[pass] -= gc;
                jitMillis[pass] = compiler.getTotalCompilationTime() - jit;
            }
        }
        if (JSON_REPORT) {
            JSONObject report = new JSONObject().put("name",name).put("iterations",count)
                .put("nsPerOp",raw(samples)).put("bytesPerOp",raw(allocated));
            if (JVM_COUNTERS) report.put("warmup",WARMUP).put("gcMsPerBatch",raw(gcMillis)).put("jitMsPerBatch",raw(jitMillis));
            System.out.println(report);
            return;
        }
        Arrays.sort(samples);
        Arrays.sort(allocated);
        System.out.printf("%s: %.5f ms/op, %d B/op (medians)%n", name, samples[3] / 1e6, allocated[3]);
    }

    private record Prompt(String text, String label) {}

    private static void navigation(String name, int size, int count, Prompt... samples) throws Exception {
        JSONObject[] items = new JSONObject[size];
        for (int i = 0; i < size; i++) {
            Prompt sample = samples[i % samples.length];
            items[i] = new JSONObject().put("text", sample.text().replace("{n}", Integer.toString(i)));
            String expected = sample.label().replace("{n}", Integer.toString(i));
            if (!expected.equals(ChatRows.navigationText(items[i]))) throw new AssertionError(name + "/" + i);
        }
        // Mirror jumpDialog's numbered labels without creating Android views.
        measure("navigation/" + size + " " + name, count, size, () -> {
            List<String> labels = new ArrayList<>();
            for (int i = 0; i < size; i++) labels.add((i + 1) + ". " + ChatRows.navigationText(items[i]));
            return labels.size();
        });
    }

    private static void navigation() throws Exception {
        Prompt plain = new Prompt("Question {n}: check the draft", "Question {n}: check the draft");
        Prompt lines = new Prompt("  Question {n}\n  check   the\n draft  ", "Question {n} check the draft");
        Prompt visual = new Prompt("## My request:\nQuestion {n} \uE200visualize\uE202{}\uE201  draft", "Question {n} draft");
        Prompt reply = new Prompt("<send_user_message_question_reply>[{\"answer\":\"yes {n}\"},{\"answer\":\"next\"}]"
            + "</send_user_message_question_reply>", "yes {n}\uFF1Bnext");
        Prompt context = new Prompt("<in-app-browser-context>page</in-app-browser-context>\n## My request:\nQuestion {n}", "Question {n}");
        Prompt paste = new Prompt("sample  text\n".repeat(350) + "{n}", "sample text ".repeat(10));
        navigation("plain", 1, 20000, plain);
        navigation("plain", 50, 1000, plain);
        navigation("multiline", 50, 500, lines);
        navigation("visual", 50, 500, visual);
        navigation("reply", 50, 500, reply);
        navigation("context", 50, 500, context);
        navigation("paste", 50, 30, paste);
        navigation("mixed", 50, 200, plain, lines, plain, context, reply, plain, visual, lines, plain, paste);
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
        if (JSON_REPORT) {
            System.out.println(new JSONObject().put("name","history bytes/" + name)
                .put("plainBytes",plain.length).put("sealedBytes",sealed.length));
        } else System.out.printf("history bytes/%s: %d plain, %d sealed%n", name, plain.length, sealed.length);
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

    private static void stream(int size, ChatRows.History history, Map<String, Boolean> choices, int count, int steps) throws Exception {
        String body = "example text\n".repeat(350);
        JSONArray turns = new JSONArray();
        for (int i = 0; i < size; i++) turns.put(withRowCount(turn(i, i == size - 1, body + i), steps + 2));
        JSONObject chat = new JSONObject().put("id", "chat").put("ready", true).put("activeTurnId", "t" + (size - 1));
        JSONArray threads = new JSONArray().put(MobileState.copyFields(chat).put("turns", turns));
        String name = "stream to rows/" + size + (history == null ? " uncached" : " cached");
        int expected = (steps + 3) * size;
        if (choices != null) {
            for (int i = 0; i < 24; i++) threads.put(changesThread("background-" + i, 50, false));
            name = "stream to visible/" + size + " + 24 background, " + choices.size() + " open, " + steps + " steps";
            expected = visibleSize(size, choices.size(), steps);
        }
        JSONObject initial = new JSONObject().put("version", 0).put("threads", threads);
        measure(name, count, expected, new Operation() {
            final SentMessages sent = new SentMessages();
            JSONObject state = initial;
            int revision;
            public int run() throws Exception {
                String text = body + ++revision;
                JSONObject live = withRowCount(turn(size - 1, true, text), steps + 2);
                JSONObject update = MobileState.copyFields(chat).put("turns", new JSONArray().put(live));
                state = MobileState.merge(state, new JSONObject().put("sync", "delta").put("baseVersion", revision - 1)
                    .put("version", revision).put("threads", new JSONArray().put(update)));
                JSONObject transcript = sent.project(state.getJSONArray("threads").getJSONObject(0));
                List<ChatRows.Row> rows = ProcessRows.prepare(ChatRows.build(transcript, history));
                if (choices != null) {
                    if (state.getJSONArray("threads").length() != 25) throw new AssertionError("lost background chats");
                    rows = ProcessRows.visible(rows, choices);
                }
                JSONObject last = rows.get(rows.size() - 1).data;
                if (!text.equals(last.getString("text")) || !last.getBoolean("streaming")) throw new AssertionError("stale reply");
                return rows.size();
            }
        });
    }

    private static Map<String, Boolean> openLastGroups(List<ChatRows.Row> prepared, int open) {
        Map<String, Boolean> choices = new HashMap<>();
        for (int i = prepared.size() - 1; i >= 0 && choices.size() < open; i--) {
            ChatRows.Row row = prepared.get(i);
            if ("process".equals(row.type)) choices.put(row.key, true);
        }
        if (choices.size() != open) throw new AssertionError("missing groups");
        return choices;
    }

    private static int visibleSize(int size, int open, int steps) {
        // User, process header and reply, plus the expanded steps and any bottom toggle.
        return 3 * size + open * (steps + (steps >= 5 ? 1 : 0));
    }

    private static void visibleGroups(int steps) throws Exception {
        JSONObject chat = changesThread("chat", 50, true);
        JSONArray turns = chat.getJSONArray("turns");
        for (int i = 0; i < turns.length(); i++) withRowCount(turns.getJSONObject(i), steps + 2);
        List<ChatRows.Row> prepared = ProcessRows.prepare(ChatRows.build(chat));
        if (prepared.size() != (steps + 3) * 50) throw new AssertionError("unexpected prepared rows");
        ChatRows.Row reply = prepared.get(prepared.size() - 1);
        for (int open : new int[]{0, 1, 10, 50}) {
            Map<String, Boolean> choices = openLastGroups(prepared, open);
            var check = ProcessRows.visible(prepared, choices);
            int footers = 0;
            for (int i = 0; i < check.size(); i++) {
                ChatRows.Row row = check.get(i);
                if (!"processEnd".equals(row.type)) continue;
                ChatRows.Row header = check.get(i - steps - 1);
                if (!choices.containsKey(header.key) || !(header.key + ":end").equals(row.key)
                        || !row.signature.equals(new ChatRows.Signature("processEnd", header.data.toString(), null))) {
                    throw new AssertionError("stale process footer");
                }
                footers++;
            }
            if (footers != (steps >= 5 ? open : 0)) throw new AssertionError("unexpected footer count");
            String name = "visible/50 turns, " + open + " open, " + steps + " steps";
            measure(name, 5000, visibleSize(50, open, steps), () -> {
                var rows = ProcessRows.visible(prepared, choices);
                if (rows.get(rows.size() - 1) != reply) throw new AssertionError("lost reply");
                return rows.size();
            });
        }
        stream(50, new ChatRows.History(), openLastGroups(prepared, 10), 500, steps);
    }

    private static void visible() throws Exception {
        visibleGroups(2);
        JSONArray tools = new JSONArray();
        for (int i = 0; i < 100; i++) tools.put(new JSONObject().put("type", "tool").put("id", "tool" + i));
        JSONObject current = changesThread("chat", 1, true);
        current.getJSONArray("turns").getJSONObject(0).put("timeline", tools);
        var active = ProcessRows.prepare(ChatRows.build(current));
        Map<String, Boolean> defaults = new HashMap<>();
        measure("visible/100 current steps", 5000, active.size() + 1, () -> ProcessRows.visible(active, defaults).size());

        visibleGroups(5);
    }

    private static void prepareHistory(int groups, int steps, int count) throws Exception {
        JSONObject chat = changesThread("chat", groups, false);
        JSONArray turns = chat.getJSONArray("turns");
        for (int i = 0; i < groups; i++) withRowCount(turns.getJSONObject(i), steps + 2);
        var input = ChatRows.build(chat);
        var initial = ProcessRows.prepare(input);
        var reused = ProcessRows.prepare(input);
        String name = "prepare/" + groups + " groups, " + steps + " steps";
        if (!initial.equals(reused) || initial.size() != groups * (steps + 3)) throw new AssertionError(name);
        for (int i = 0; i < initial.size(); i += steps + 3) {
            var header = initial.get(i + 1).data;
            if (header.getInt("count") != steps || header.getBoolean("current")
                    || header.getInt("tools") != (steps == 1 ? 1 : steps - 1)
                    || header.getBoolean("thinking") != (steps > 1) || header.getInt("failed") != 0) {
                throw new AssertionError(name);
            }
        }
        measure(name, count, initial.size(), () -> ProcessRows.prepare(input).size());
    }

    private static void prepareChanges(String name, List<ChatRows.Row> before, List<ChatRows.Row> after,
                                       int steps, int failed, boolean current) throws Exception {
        measure("prepare/" + name, 5000, 1, new Operation() {
            boolean changed;
            public int run() throws Exception {
                changed = !changed;
                var input = changed ? after : before;
                var rows = ProcessRows.prepare(input);
                var header = rows.get(0).data;
                return rows.size() == input.size() + 1 && header.getInt("count") == (changed ? steps : 2)
                    && header.getInt("failed") == (changed ? failed : 0)
                    && header.getBoolean("current") == (!changed || current)
                    && rows.get(rows.size() - 1) == input.get(input.size() - 1) ? 1 : 0;
            }
        });
    }

    private static void prepareLayout(String name, List<ChatRows.Row> rows, int headers) throws Exception {
        var input = new ArrayList<>(rows);
        var result = ProcessRows.prepare(input);
        if (result == input || result.size() != input.size() + headers || !result.equals(ProcessRows.prepare(input))
                || result.stream().filter(row -> "process".equals(row.type)).count() != headers) {
            throw new AssertionError(name);
        }
        measure("prepare/" + name, 3000, result.size(), () -> ProcessRows.prepare(input).size());
    }

    private static void prepare() throws Exception {
        prepareHistory(50, 1, 3000);
        prepareHistory(50, 2, 3000);
        prepareHistory(50, 5, 2000);
        prepareHistory(1, 100, 5000);
        prepareHistory(50, 100, 150);
        var summary = new ChatRows.Row("t0:s", "summaries", new JSONObject());
        var tool = new ChatRows.Row("t0:a", "tool", new JSONObject().put("status", "completed"));
        var next = new ChatRows.Row("t1:b", "tool", new JSONObject().put("exitCode", 0));
        var failed = new ChatRows.Row("t0:a", "tool", new JSONObject().put("status", "failed"));
        var reply = new ChatRows.Row("t1:r", "message", new JSONObject());
        var active = List.of(summary, tool);
        prepareChanges("adjacent turn", active, List.of(summary, tool, next), 3, 0, true);
        prepareChanges("failure", active, List.of(summary, failed), 2, 1, true);
        prepareChanges("reply", active, List.of(summary, tool, reply), 2, 0, false);

        var bodies = new ArrayList<ChatRows.Row>();
        var summaries = new ArrayList<ChatRows.Row>();
        var alternating = new ArrayList<ChatRows.Row>();
        for (int i = 0; i < 50; i++) {
            var message = new ChatRows.Row("m" + i, "message", new JSONObject());
            bodies.add(new ChatRows.Row("u" + i, "user", new JSONObject()));
            bodies.add(message);
            summaries.add(new ChatRows.Row("s" + i, "summaries", new JSONObject()));
            summaries.add(message);
            if (i > 0) alternating.add(message);
            alternating.add(new ChatRows.Row("t" + i, "tool", new JSONObject()));
        }
        prepareLayout("100 body rows", bodies, 0);
        prepareLayout("50 summaries and replies", summaries, 0);
        prepareLayout("50 alternating tools", alternating, 50);
        bodies.add(tool);
        prepareLayout("one trailing tool", bodies, 1);
        bodies.remove(bodies.size() - 1);
        bodies.add(0, tool);
        prepareLayout("one leading tool", bodies, 1);

        var mixed = new ArrayList<>(active);
        for (int i = 1; i < 100; i++) {
            mixed.add(new ChatRows.Row("r" + i, "message", new JSONObject()));
            mixed.add(new ChatRows.Row("cmd" + i, "tool", new JSONObject()));
        }
        prepareLayout("two steps then 99 single tools", mixed, 100);
        for (int index : new int[]{0, 24, 49}) {
            var chat = changesThread("chat", 50, false);
            withRowCount(chat.getJSONArray("turns").getJSONObject(index), 102);
            var input = ChatRows.build(chat);
            if (input.size() != 298) throw new AssertionError("unexpected mixed history");
            prepareLayout("49 short groups, 100 steps at " + index, input, 50);
        }
    }

    private static void replyMerge(String name, String prefix, boolean append) throws Exception {
        String suffix = " next fragment\n";
        String expected = prefix + suffix;
        String base = append ? prefix : prefix + "old";
        JSONObject prior = turn(0, true, base).put("agentMessages", new JSONArray().put(base));
        JSONObject chat = new JSONObject().put("id", "chat").put("ready", true).put("historyReady", true)
            .put("revision", 1).put("activeTurnId", "t0").put("turns", new JSONArray().put(prior));
        JSONObject previous = new JSONObject().put("version", 1).put("online", true).put("selectedThreadId", "chat")
            .put("threads", new JSONArray().put(chat));
        JSONObject proof = new JSONObject().put("length", prefix.length()).put("sha256", Digests.sha256(prefix));
        JSONObject row = new JSONObject().put("id", "chat").put("revision", 2);
        if (append) {
            row.put("replyAppend", proof.put("base", 1).put("turn", "t0").put("id", "a").put("text", suffix));
        } else {
            row = MobileState.copyFields(chat).put("revision", 2).put("turns", new JSONArray().put(
                turn(0, true, suffix).put("replyPrefix", proof).put("repliesFromTimeline", 1)));
        }
        JSONObject delta = new JSONObject().put("sync", "delta").put("baseVersion", 1).put("version", 2)
            .put("threads", new JSONArray().put(row));
        measure((append ? "append/" : "prefix/") + name, 500, 1, () -> {
            JSONObject result = MobileState.merge(previous, delta).getJSONArray("threads").getJSONObject(0)
                .getJSONArray("turns").getJSONObject(0);
            return expected.equals(result.getJSONArray("timeline").getJSONObject(3).getString("text"))
                && expected.equals(result.getJSONArray("agentMessages").getString(0)) ? 1 : 0;
        });
    }

    private static void backgroundChats(int count) throws Exception {
        backgroundChats(count, null);
    }

    private static void backgroundChats(int count, JSONArray catalog) throws Exception {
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
        if (catalog != null) base.put("selectedThreadId", "chat0");
        String name = catalog == null ? "delta/24 followed chats" : "delta + catalog/24 of " + catalog.length();
        measure(name, count, 50, () -> {
            JSONObject state = MobileState.merge(base, delta);
            if (catalog != null) state = MobileState.pruneCatalog(state, catalog);
            JSONArray rows = state.getJSONArray("threads");
            if (rows.length() != 24 || !rows.getJSONObject(23).getBoolean("metadataOnly")) throw new AssertionError();
            return rows.getJSONObject(23).getJSONArray("turns").length();
        });
    }

    private static JSONArray catalog(int size) throws Exception {
        JSONArray rows = new JSONArray();
        for (int i = 0; i < size; i++) rows.put(new JSONObject().put("id", "chat" + i));
        return rows;
    }

    private static void prune(String name, JSONArray catalog, int count, int start, int stride) throws Exception {
        JSONArray threads = new JSONArray();
        for (int i = 0; i < count; i++) threads.put(new JSONObject().put("id", "chat" + (start + i * stride)));
        JSONObject state = new JSONObject().put("threads", threads).put("selectedThreadId", "chat" + start);
        boolean missing = start >= catalog.length();
        String selected = missing ? "chat0" : "chat" + start;
        measure("catalog/" + name, 2000, missing ? 0 : count, () -> {
            JSONObject result = MobileState.pruneCatalog(state, catalog);
            JSONArray kept = result.getJSONArray("threads");
            if (!selected.equals(result.getString("selectedThreadId")) || !result.getBoolean("catalogAuthoritative")
                    || result.has("recoveredSelectionFrom") != missing
                    || (!missing && kept.getJSONObject(count - 1) != threads.getJSONObject(count - 1))) {
                throw new AssertionError("incorrect catalog result");
            }
            return kept.length();
        });
    }

    private static void catalogs() throws Exception {
        JSONArray large = catalog(300);
        prune("1 of 1", catalog(1), 1, 0, 1);
        prune("24 of 24", catalog(24), 24, 0, 1);
        prune("1 of 300 first", large, 1, 0, 1);
        prune("1 of 300 last", large, 1, 299, 1);
        prune("1 of 300 removed", large, 1, 300, 1);
        prune("24 of 300 first", large, 24, 0, 1);
        prune("24 of 300 spread", large, 24, 0, 13);
        prune("300 of 300", large, 300, 0, 1);
        backgroundChats(2000, large);
    }

    private static JSONObject changesThread(String id, int size, boolean live) throws Exception {
        JSONArray turns = new JSONArray();
        for (int i = 0; i < size; i++) {
            String text = "Reply " + i;
            turns.put(turn(i, live && i == size - 1, text)
                .put("startedAtMs", 1000L + i)
                .put("agentMessages", new JSONArray().put(text)));
        }
        JSONObject thread = new JSONObject().put("id", id).put("ready", true)
            .put("historyReady", true).put("revision", 1).put("turns", turns);
        if (live) thread.put("activeTurnId", "t" + (size - 1));
        return thread;
    }

    private static JSONObject withRowCount(JSONObject turn, int width) throws Exception {
        if (width == 4) return turn;
        JSONArray items = turn.getJSONArray("timeline");
        JSONArray timeline = new JSONArray();
        if (width >= 2) timeline.put(items.getJSONObject(0));
        if (width >= 4) timeline.put(items.getJSONObject(1));
        if (width >= 3) timeline.put(items.getJSONObject(2));
        while (timeline.length() < width - 1) {
            timeline.put(new JSONObject().put("type", "tool").put("id", "tool" + timeline.length()).put("status", "completed"));
        }
        return turn.put("timeline", timeline.put(items.getJSONObject(3)));
    }

    private enum CacheCase { ALIGNED, REORDERED, EDITED, RESIZED }

    private static void rowCache(int size, int width, CacheCase scenario) throws Exception {
        boolean reorder = scenario == CacheCase.REORDERED, replace = scenario == CacheCase.EDITED;
        int updatedWidth = scenario == CacheCase.RESIZED ? 5 : 4;
        JSONObject first = changesThread("chat", size, true);
        JSONArray original = first.getJSONArray("turns");
        JSONArray alternate = new JSONArray();
        for (int i = 0; i < size - 1; i++) {
            int index = reorder ? size - 2 - i : i;
            JSONObject past = withRowCount(original.getJSONObject(index), width);
            alternate.put(replace ? withRowCount(turn(index, false, "edited " + index), width) : past);
        }
        alternate.put(withRowCount(turn(size - 1, true, "updated"), updatedWidth));
        JSONObject second = MobileState.copyFields(first).put("turns", alternate);
        String name = "row cache/" + size + " " + scenario.name().toLowerCase(java.util.Locale.ROOT)
            + (width == 4 ? "" : ", " + width + " rows/turn");
        ChatRows.History history = new ChatRows.History();
        List<ChatRows.Row> before = ChatRows.build(first, history);
        List<ChatRows.Row> after = ChatRows.build(second, history);
        for (int i = 0; i < size - 1; i++) {
            int oldIndex = reorder ? size - 2 - i : i;
            boolean reuse = !replace && size - 1 - Math.min(i, oldIndex) <= 50;
            for (int j = 0; j < width; j++) {
                if ((before.get(oldIndex * width + j) == after.get(i * width + j)) != reuse) throw new AssertionError(name);
            }
            if (!((replace ? "edited " : "Reply ") + oldIndex).equals(after.get((i + 1) * width - 1).data.getString("text"))) {
                throw new AssertionError(name);
            }
        }
        String initial = "Reply " + (size - 1);
        measure(name, replace ? 150 : 2500, width * (size - 1), new Operation() {
            boolean updated = true;
            public int run() throws Exception {
                updated = !updated;
                List<ChatRows.Row> rows = ChatRows.build(updated ? second : first, history);
                ChatRows.Row last = rows.get(rows.size() - 1);
                if (!(updated ? "updated" : initial).equals(last.data.getString("text"))
                        || !last.data.getBoolean("streaming")) throw new AssertionError(name);
                return rows.size() - (updated ? updatedWidth : 4);
            }
        });
    }

    private static void turnOrder(int count, int size, String field, boolean append, boolean reorder) throws Exception {
        JSONObject chat = changesThread("chat", size, !append);
        JSONObject base = new JSONObject().put("version", 1).put("threads", new JSONArray().put(chat));
        int last = append ? size : size - 1;
        boolean partial = "recentTurnOrder".equals(field);
        int start = partial ? last - 4 : 0;
        String[] expected = new String[last + 1];
        for (int i = 0; i <= last; i++) expected[i] = "t" + i;
        if (reorder) {
            // Keep the window anchor and live turn fixed, swap two cached turns.
            String tmp = expected[last - 2];
            expected[last - 2] = expected[last - 1];
            expected[last - 1] = tmp;
        }
        JSONArray order = new JSONArray();
        for (int i = start; i <= last; i++) order.put(expected[i]);
        JSONObject row = new JSONObject().put("id", "chat").put("ready", true).put("historyReady", true)
            .put("revision", 2).put("activeTurnId", expected[last]).put(field, order)
            .put("turns", new JSONArray().put(turn(last, true, "updated").put("repliesFromTimeline", 1)));
        if (partial) row.put("historyPartial", true).put("historyPending", true);
        JSONObject delta = new JSONObject().put("sync", "delta").put("baseVersion", 1).put("version", 2)
            .put("threads", new JSONArray().put(row));
        int keep = Math.min(50, expected.length);
        String name = field + "/" + size + (append ? " append" : reorder ? " reorder" : " aligned");
        JSONObject result = MobileState.merge(base, delta).getJSONArray("threads").getJSONObject(0);
        JSONArray turns = result.getJSONArray("turns");
        if (result.has("historyPending") || turns.length() != keep) throw new AssertionError(name);
        for (int i = 0; i < keep; i++) {
            if (!expected[expected.length - keep + i].equals(turns.getJSONObject(i).getString("id"))) {
                throw new AssertionError(name);
            }
        }
        Operation merge = () -> {
            JSONArray merged = MobileState.merge(base, delta).getJSONArray("threads").getJSONObject(0).getJSONArray("turns");
            if (!"updated".equals(merged.getJSONObject(keep - 1).getJSONArray("agentMessages").getString(0))) {
                throw new AssertionError(name);
            }
            return merged.length();
        };
        measure(name, count, keep, merge);
        if (partial && !append && !reorder) {
            row.remove(field);
            measure("no order/" + size + " aligned", count, keep, merge);
        }
    }

    private enum PageCase { STREAM, SWITCH, FIRST }

    private static void pagedHistory(int size, int window, int count, PageCase scenario, boolean rows) throws Exception {
        boolean switchPage = scenario == PageCase.SWITCH;
        JSONObject[] pages = new JSONObject[2], frames = new JSONObject[2];
        JSONArray order = new JSONArray(), recent = new JSONArray();
        for (int i = size - 5; i < size; i++) order.put("t" + i);
        for (int i = size - window; i < size - 1; i++) recent.put(turn(i, false, "cached " + i));
        for (int f = 0; f < 2; f++) {
            pages[f] = changesThread("chat", size, false).put("nextCursor", "more");
            JSONArray turns = new JSONArray();
            for (int i = 0; i < recent.length(); i++) turns.put(recent.getJSONObject(i));
            turns.put(turn(size - 1, true, "stream " + f));
            frames[f] = new JSONObject().put("id", "chat").put("ready", true).put("historyReady", true)
                .put("historyPartial", true).put("recentTurnOrder", order).put("activeTurnId", "t" + (size - 1))
                .put("turns", turns);
        }
        String name = (rows ? "page to rows/" : "page/") + size + "+" + window + " "
            + scenario.name().toLowerCase(java.util.Locale.ROOT);
        SentMessages sent = new SentMessages();
        ChatRows.History history = new ChatRows.History();
        for (int step = 0; step < 4; step++) {
            JSONObject live = frames[step % 2], page = pages[switchPage ? step % 2 : 0];
            JSONObject projected = sent.project(live, page);
            JSONArray merged = projected.getJSONArray("turns");
            if (merged.length() != size || projected.has("nextCursor")) throw new AssertionError(name);
            for (int i = 0; i < size; i++) {
                int local = i + window - size;
                JSONObject expected = local < 0 ? page.getJSONArray("turns").getJSONObject(i)
                    : live.getJSONArray("turns").getJSONObject(local);
                if (merged.getJSONObject(i) != expected) throw new AssertionError(name + " at " + i);
            }
        }
        measure(name, count, size, new Operation() {
            int step;
            public int run() throws Exception {
                int f = step++ & 1;
                SentMessages messages = scenario == PageCase.FIRST ? new SentMessages() : sent;
                JSONObject projected = messages.project(frames[f], pages[switchPage ? f : 0]);
                JSONArray merged = projected.getJSONArray("turns");
                if (merged.getJSONObject(size - 1) != frames[f].getJSONArray("turns").getJSONObject(window - 1))
                    throw new AssertionError(name);
                if (rows) {
                    ChatRows.History cache = scenario == PageCase.FIRST ? new ChatRows.History() : history;
                    var prepared = ProcessRows.prepare(ChatRows.build(projected, cache));
                    if (prepared.size() != 5 * size) throw new AssertionError(name);
                    if (!(f == 0 ? "stream 0" : "stream 1").equals(prepared.get(prepared.size() - 1).data.optString("text")))
                        throw new AssertionError(name);
                }
                return merged.length();
            }
        });
    }

    private static void changesScenario(String name, int size, int background) throws Exception {
        JSONArray threads = new JSONArray();
        threads.put(changesThread("chat", size, true));
        for (int i = 0; i < background; i++) threads.put(changesThread("background-" + i, 50, false));
        JSONObject previous = new JSONObject().put("version", 1).put("online", true)
            .put("selectedThreadId", "chat").put("threads", threads);
        JSONObject proof = new JSONObject().put("base", 1).put("turn", "t" + (size - 1))
            .put("id", "a").put("length", ("Reply " + (size - 1)).length())
            .put("sha256", Digests.sha256("Reply " + (size - 1))).put("text", " next");
        JSONObject row = new JSONObject().put("id", "chat").put("revision", 2).put("replyAppend", proof);
        JSONObject delta = new JSONObject().put("sync", "delta").put("baseVersion", 1).put("version", 2)
            .put("threads", new JSONArray().put(row));
        JSONObject current = MobileState.merge(previous, delta);
        JSONArray beforeRows = previous.getJSONArray("threads"), afterRows = current.getJSONArray("threads");
        if (background > 0 && beforeRows.getJSONObject(1).getJSONArray("turns")
                != afterRows.getJSONObject(1).getJSONArray("turns")) {
            throw new AssertionError("background history was copied");
        }
        if (MobileState.changes(previous, current).turnFinished
                || MobileState.changes(previous, current).alerts.length() != 0) {
            throw new AssertionError("unexpected change notification");
        }
        measure("changes/" + name, 300, 0, () -> {
            MobileState.Changes result = MobileState.changes(previous, current);
            return result.turnFinished || result.alerts.length() != 0 ? 1 : 0;
        });
    }

    private static void changes() throws Exception {
        changesScenario("1 turn", 1, 0);
        changesScenario("50 turns", 50, 0);
        changesScenario("50 turns + 24 background", 50, 24);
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

    // Replay the exact gzip frames after measuring desktop latency; JVM startup is never on its clock.
    private static void live(String name) throws Exception {
        DataInputStream input = new DataInputStream(new java.io.BufferedInputStream(System.in));
        var wire = new java.util.ArrayList<byte[]>();
        for (;;) {
            input.mark(1);
            if (input.read() < 0) break;
            input.reset();
            int length = input.readInt();
            if (length <= 0 || length > 1024*1024 || wire.size() > 32) throw new AssertionError("Unexpected frame");
            byte[] bytes = new byte[length+4];
            java.nio.ByteBuffer.wrap(bytes).putInt(length);
            input.readFully(bytes,4,length);
            wire.add(bytes);
        }
        StringBuilder expected = new StringBuilder();
        if ("long".equals(name)) {
            for (int i=0;i<190;i++) {
                if (i>0) expected.append('\n');
                expected.append(Digests.sha256("line-"+i));
            }
        }
        int seedLength = expected.length();
        for (int i=0;i<32;i++) expected.append(' ').append(i).append(' ').append(Digests.sha256("sample-"+i),0,25).append('\n');
        String target = expected.toString();
        var memory = (com.sun.management.ThreadMXBean)ManagementFactory.getThreadMXBean();
        if (!memory.isThreadAllocatedMemoryEnabled()) throw new IllegalStateException("Thread allocation counters required");
        long[] costs = new long[15], allocated = new long[15];
        for (int pass=-10;pass<costs.length;pass++) {
            JSONObject state = null;
            ChatRows.History history = new ChatRows.History();
            SentMessages sent = new SentMessages();
            int size = seedLength;
            long before = memory.getCurrentThreadAllocatedBytes(), started = System.nanoTime();
            for (int i=0;i<wire.size();i++) {
                JSONObject frame = RemoteApi.readFrame(new DataInputStream(new java.io.ByteArrayInputStream(wire.get(i))));
                JSONObject previous = state;
                state = MobileState.merge(previous,frame).put("online",true).put("selectedThreadId","synthetic");
                if (MobileState.changes(previous,state).turnFinished) throw new AssertionError("Unexpected completion");
                JSONObject chat = sent.project(state.getJSONArray("threads").getJSONObject(0));
                List<ChatRows.Row> rows = ProcessRows.visible(ProcessRows.prepare(ChatRows.build(chat,history)),java.util.Map.of());
                if (i == 0) continue;
                String text = rows.get(rows.size()-1).data.getString("text");
                JSONObject turn = chat.getJSONArray("turns").getJSONObject(0);
                if (text.length() <= size || !target.startsWith(text) || !text.equals(turn.getJSONArray("agentMessages").getString(0)))
                    throw new AssertionError("Wrong mobile frame " + i);
                size = text.length();
            }
            if (size != target.length()) throw new AssertionError("Incomplete mobile transcript");
            if (pass >= 0) {
                costs[pass] = System.nanoTime()-started;
                allocated[pass] = memory.getCurrentThreadAllocatedBytes()-before;
            }
        }
        var result = new JSONObject().put("verified", wire.size()).put("javaNs",raw(costs))
            .put("allocatedBytes",raw(allocated));
        Arrays.sort(costs);
        Arrays.sort(allocated);
        System.out.println(result.put("javaMs",costs[7]/1e6).put("allocated",allocated[7]));
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && "--navigation".equals(args[0])) {
            navigation();
            return;
        }
        if (args.length == 1 && "--reply-merge".equals(args[0])) {
            replyMerge("short", "x".repeat(128), true);
            for (boolean append : new boolean[]{true, false}) {
                replyMerge("long", "x".repeat(12288), append);
                replyMerge("mixed", "\u540c\u6b65ab".repeat(3072), append);
            }
            return;
        }
        if (args.length == 1 && "--changes".equals(args[0])) {
            changes();
            return;
        }
        if (args.length == 1 && "--prepare".equals(args[0])) {
            prepare();
            return;
        }
        if (args.length == 1 && "--visible".equals(args[0])) {
            visible();
            return;
        }
        if (args.length == 2 && "--live".equals(args[0])) {
            live(args[1]);
            return;
        }
        if (args.length == 1 && "--costs".equals(args[0])) {
            costs();
            return;
        }
        if (args.length == 3 && "--frames".equals(args[0])) {
            frames(Integer.parseInt(args[1]), args[2]);
            return;
        }
        if (args.length == 1 && "--delta-merge".equals(args[0])) {
            backgroundChats(10000);
            return;
        }
        if (args.length == 1 && "--catalog".equals(args[0])) {
            catalogs();
            return;
        }
        if (args.length == 1 && "--row-cache".equals(args[0])) {
            for (int size : new int[]{1, 5, 50, 52}) rowCache(size, 4, CacheCase.ALIGNED);
            rowCache(50, 4, CacheCase.REORDERED);
            rowCache(50, 4, CacheCase.EDITED);
            rowCache(50, 4, CacheCase.RESIZED);
            for (int width : new int[]{1, 2, 3, 5, 32, 100, 200}) rowCache(50, width, CacheCase.ALIGNED);
            return;
        }
        if (args.length == 1 && "--paged-history".equals(args[0])) {
            for (PageCase replace : new PageCase[]{PageCase.STREAM, PageCase.SWITCH}) {
                pagedHistory(15, 5, 10000, replace, false);
                pagedHistory(15, 50, 5000, replace, false);
                pagedHistory(150, 50, 2500, replace, false);
                pagedHistory(1500, 50, 300, replace, false);
            }
            pagedHistory(150, 50, 500, PageCase.STREAM, true);
            pagedHistory(1500, 50, 50, PageCase.STREAM, true);
            pagedHistory(150, 50, 250, PageCase.SWITCH, true);
            return;
        }
        if (args.length == 2 && "--page-cache".equals(args[0])) {
            // A single workload per JVM avoids carrying the previous scenario's compilation profile.
            if ("wide".equals(args[1])) rowCache(50, 32, CacheCase.ALIGNED);
            else {
                PageCase scenario = PageCase.valueOf(args[1].toUpperCase(java.util.Locale.ROOT));
                pagedHistory(1500, 50, scenario == PageCase.STREAM ? 50 : 20, scenario, true);
            }
            return;
        }
        if (args.length == 1 && "--page-cache".equals(args[0])) {
            for (PageCase scenario : PageCase.values()) {
                pagedHistory(150, 50, scenario == PageCase.STREAM ? 500 : 250, scenario, true);
                pagedHistory(1500, 50, scenario == PageCase.STREAM ? 50 : 20, scenario, true);
            }
            rowCache(50, 4, CacheCase.ALIGNED);
            rowCache(50, 4, CacheCase.EDITED);
            rowCache(50, 32, CacheCase.ALIGNED);
            return;
        }
        if ((args.length == 1 || args.length == 2) && "--turn-order".equals(args[0])) {
            int count = args.length == 2 ? Integer.parseInt(args[1]) : 5000;
            if (count <= 0) throw new IllegalArgumentException("positive batch size required");
            turnOrder(count, 1, "turnOrder", false, false);
            turnOrder(count, 5, "turnOrder", false, false);
            turnOrder(count, 5, "turnOrder", false, true);
            turnOrder(count, 50, "recentTurnOrder", false, false);
            turnOrder(count, 50, "recentTurnOrder", false, true);
            turnOrder(count, 50, "recentTurnOrder", true, false);
            turnOrder(count, 50, "turnOrder", false, false);
            replyMerge("short", "x".repeat(128), true);
            return;
        }
        if (args.length == 1 && ("--rows".equals(args[0]) || "--rows-steady".equals(args[0]))) {
            boolean steady = "--rows-steady".equals(args[0]);
            for (int size : new int[]{1, 50}) {
                int count = steady ? 1000 : (size == 1 ? 300 : 15);
                stream(size, null, null, count, 2);
                stream(size, new ChatRows.History(), null, count, 2);
            }
            backgroundChats(steady ? 1000 : 100);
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
