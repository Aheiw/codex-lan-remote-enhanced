package dev.codexlan.remote;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONObject;

/** Real pinned HTTPS client, synthetic data only. Use the unit-test android.jar. */
public final class TransferBenchmark {
    public static void main(String[] args) throws Exception {
        var api = new RemoteApi(args[0], args[1], "1".repeat(64));
        if (args.length > 3 && args[3].equals("recovery")) {
            System.out.println(recovery(api));
            return;
        }
        if (args.length > 3 && args[3].equals("cut")) {
            System.out.println(interruptedStream(api));
            return;
        }
        Path file = Path.of(args[2]);
        String digest = digest(file);
        if (args.length > 3 && args[3].equals("concurrent")) {
            System.out.println(concurrent(api,file,digest));
            return;
        }
        var results = new JSONObject();
        JSONArray traces = null;
        if (args.length > 4 && args[4].equals("progress-v1")) {
            traces = new JSONArray();
            results.put("clientDownloads", traces);
        }
        if (args.length > 3 && args[3].equals("download")) {
            results.put("downloadMs", download(api, file, digest, 1, traces));
            results.put("warmDownloadMs", download(api, file, digest, 2, traces));
            System.out.println(results);
            return;
        }
        if (args.length > 3 && args[3].equals("idle")) {
            var times = new org.json.JSONArray();
            for (int i=0;i<4;i++) {
                if (i>0) Thread.sleep(4500);
                var body=new JSONObject().put("threadId","bench").put("op","start").put("text","test-"+i);
                long start=System.nanoTime();
                var result=api.readChannel().call("POST","/v1/command",body,UUID.randomUUID().toString());
                if (!result.getString("text").equals("test-"+i)) throw new AssertionError("Wrong receipt");
                if (i>0) times.put(elapsed(start));
            }
            System.out.println(new JSONObject().put("afterIdleMs",times));
            return;
        }
        int confirmed = 0;
        for (int i = 0; i < 12; i++) {
            var payload = new JSONObject().put("threadId", "bench").put("op", "start").put("text", "test-" + i);
            try {
                JSONObject result = api.call("POST", "/v1/command", payload, UUID.randomUUID().toString());
                if (!result.getString("text").equals("test-" + i)) throw new AssertionError("Wrong receipt");
                confirmed++;
            } catch (java.io.IOException lost) {
                if (i % 2 == 0) throw lost;
            }
        }
        results.put("confirmed", confirmed);
        results.put("uploadMs", upload(api, file, digest, 1));
        results.put("downloadMs", download(api, file, digest, 1, traces));
        results.put("lostReceiptMs", upload(api, file, digest, 2));
        results.put("warmUploadMs", upload(api, file, digest, 3));
        results.put("warmDownloadMs", download(api, file, digest, 2, traces));
        if (Files.size(file) > 1048576) results.put("interruptedMs", upload(api, file, digest, 4));
        System.out.println(results);
    }

    private static JSONObject concurrent(RemoteApi api, Path file, String digest) throws Exception {
        long size = Files.size(file);
        if (size < 8 * 1048576) throw new IllegalArgumentException("Use at least 8 MiB");
        var commands = new JSONObject[] {
            new JSONObject().put("op","start").put("text","sample"),
            new JSONObject().put("op","interrupt").put("turnId","test"),
            new JSONObject().put("op","approve").put("requestId","test").put("decision","decline")
        };
        // The file worker only queues an action at each byte threshold. Never block it on a receipt.
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        var samples = new java.util.ArrayList<java.util.concurrent.Future<Double>>();
        var channel = api.readChannel();
        try {
            channel.call("GET", "/v1/session", null, null);
            long start = System.nanoTime();
            var fileResult = api.uploadResumable(file.toFile(), "bench", "test.zip", "application/zip", "benchmark-transfer-01",
                digest, api.cancellationToken(), (bytes,retries) -> {
                    int index = samples.size();
                    if (index >= commands.length || bytes < size * (1 + index * 4) / 16) return;
                    long queued = System.nanoTime();
                    samples.add(executor.submit(() -> {
                        var command = commands[index].put("threadId","bench");
                        JSONObject receipt = channel.call("POST","/v1/command",command,UUID.randomUUID().toString());
                        if (!command.getString("op").equals(receipt.getString("op"))) throw new AssertionError("Wrong receipt");
                        return elapsed(queued);
                    }));
                });
            var result = new JSONObject().put("uploadMs", elapsed(start));
            if (fileResult.getLong("size") != size || samples.size() != commands.length || api.hasActiveUploads())
                throw new AssertionError("Incomplete concurrent upload");
            for (int i=0; i<commands.length; i++) result.put(commands[i].getString("op") + "Ms", samples.get(i).get());
            return result;
        } finally {
            channel.cancel();
            executor.shutdownNow();
        }
    }

    private static JSONObject interruptedStream(RemoteApi api) throws Exception {
        int deltas=0;
        double[] samples=new double[9];
        for(int round=0;round<12;round++) {
            var stream=api.readChannel();
            JSONObject state;
            String after;
            try {
                state=MobileState.merge(null,stream.readState("",true));
                after=String.valueOf(state.getLong("version"));
                try {
                    stream.readState(after,false);
                    throw new AssertionError("Incomplete frame accepted");
                } catch(java.io.EOFException expected) { /* Retain the last fully merged frame. */ }
            } finally { stream.cancel(); }
            var retry=api.readChannel();
            try {
                long start=System.nanoTime();
                JSONObject frame=retry.readState(after,true);
                JSONObject merged=MobileState.merge(state,frame);
                if(round>=3)samples[round-3]=elapsed(start);
                if("delta".equals(frame.getString("sync")))deltas++;
                if(merged.getLong("version")<=state.getLong("version") || !MobileState.selectedSnapshot(frame,"c0"))
                    throw new AssertionError("Stale reconnect");
                var before=state.getJSONArray("threads").getJSONObject(0).getJSONArray("turns");
                var turns=merged.getJSONArray("threads").getJSONObject(0).getJSONArray("turns");
                if(turns.length()!=5)throw new AssertionError("Lost history");
                for(int i=0;i<5;i++) {
                    String text=before.getJSONObject(i).getJSONArray("agentMessages").getString(0);
                    if(i==4)text=text.substring(0,text.lastIndexOf('\n'))+"\nrevision-"+(round+1);
                    var turn=turns.getJSONObject(i);
                    if(!text.equals(turn.getJSONArray("agentMessages").getString(0)) ||
                            !text.equals(turn.getJSONArray("timeline").getJSONObject(0).getString("text")))
                        throw new AssertionError("Wrong message after reconnect");
                }
            } finally { retry.cancel(); }
        }
        return timing(new JSONObject().put("deltas",deltas), "reconnect", samples);
    }

    private static JSONObject timing(JSONObject result, String key, double[] samples) throws Exception {
        var raw = new org.json.JSONArray();
        for (double ms : samples) raw.put(ms);
        java.util.Arrays.sort(samples);
        return result.put(key + "SamplesMs", raw).put(key + "Ms", samples[4]).put(key + "P95Ms", samples[8]);
    }

    private static JSONObject recovery(RemoteApi api) throws Exception {
        String[] keys={"threads","session","full","delta"};
        double[][] samples=new double[4][9];
        JSONObject state=frame(api,null,false);
        for(int round=0;round<12;round++) {
            for(int step=0;step<4;step++) {
                int test=round%2==0 ? step : (step^1);
                // Each recovered address gets a fresh TLS context, regardless of request order.
                var candidate=new RemoteApi(api.address,api.fingerprint,api.token);
                long start=System.nanoTime();
                switch(test) {
                    case 0 -> {
                        if(candidate.call("GET","/v1/threads",null,null,1500,3500).getJSONArray("threads").length()!=300)
                            throw new AssertionError("Wrong catalog");
                    }
                    case 1 -> LanRecovery.verify(candidate,System.nanoTime()+6_000_000_000L);
                    default -> state=frame(candidate,state,test==3);
                }
                if(round>=3)samples[test][round-3]=elapsed(start);
            }
        }
        var result=new JSONObject();
        for(int i=0;i<keys.length;i++) {
            timing(result, keys[i], samples[i]);
        }
        // Synthetic discovery and a stalled saved address, real pinned session validation.
        var saved=new RemoteApi(api.address,api.fingerprint,api.token);
        var current=new RemoteApi(api.address,api.fingerprint,api.token);
        long start=System.nanoTime();
        var found=LanRecovery.race(java.util.List.of("saved"),null,reply -> {
            Thread.sleep(40);
            reply.accept("discovered");
            Thread.sleep(3460);
        },name -> name.equals("saved") ? saved : current,(client,deadline) -> {
            if(client==saved){Thread.sleep(1800);throw new java.net.SocketTimeoutException();}
            LanRecovery.verify(client,deadline);
        },()->true,6000);
        if(found!=current)throw new AssertionError("No verified address");
        return result.put("discoveryMs",elapsed(start));
    }

    private static JSONObject frame(RemoteApi api, JSONObject state, boolean resume) throws Exception {
        var channel=api.readChannel();
        try {
            JSONObject frame=channel.readState(resume ? String.valueOf(state.getLong("version")) : "",true);
            if(!(resume ? "delta" : "full").equals(frame.getString("sync")) || !MobileState.selectedSnapshot(frame,"c0"))
                throw new AssertionError("Wrong window");
            JSONObject merged=MobileState.merge(state,frame);
            var turns=merged.getJSONArray("threads").getJSONObject(0).getJSONArray("turns");
            if(turns.length()!=5 || !turns.getJSONObject(4).getJSONArray("agentMessages").getString(0).contains("line 4-199:"))
                throw new AssertionError("Lost content");
            return merged;
        } finally { channel.cancel(); }
    }

    private static double upload(RemoteApi api, Path file, String digest, int index) throws Exception {
        long start = System.nanoTime();
        var result = api.uploadResumable(file.toFile(), "bench", "test.zip", "application/zip", "benchmark-transfer-0" + index,
            digest, api.cancellationToken(), (bytes, retries) -> {});
        double time = elapsed(start);
        if (result.getLong("size") != Files.size(file) || api.hasActiveUploads()) throw new AssertionError("Bad upload");
        return time;
    }

    // Only read the clock at milestones. The last write can still be buffered.
    private static final class DownloadTrace implements RemoteApi.DownloadProgress {
        final long size;
        long start;
        long previous = -1;
        double responseMs = -1, firstBlockMs = -1, halfMs = -1, lastBlockMs = -1;

        DownloadTrace(long size) { this.size = size; }

        @Override public void update(long received, long total) {
            if (total != size || received <= previous || received > size) {
                throw new AssertionError("Invalid download progress");
            }
            previous = received;
            if (received == 0) {
                responseMs = elapsed(start);
                return;
            }
            if (firstBlockMs < 0) firstBlockMs = elapsed(start);
            if (received >= size / 2 && halfMs < 0) halfMs = elapsed(start);
            if (received == size) lastBlockMs = elapsed(start);
        }

        JSONObject snapshot() throws Exception {
            if (responseMs < 0 || lastBlockMs < 0) throw new AssertionError("Missing download progress");
            return new JSONObject().put("responseMs", responseMs).put("firstBlockMs", firstBlockMs)
                .put("halfMs", halfMs).put("lastBlockMs", lastBlockMs);
        }
    }

    private static double download(RemoteApi api, Path file, String digest, int index, JSONArray traces) throws Exception {
        Path target = file.resolveSibling("download-" + index + ".part");
        DownloadTrace trace = traces == null ? null : new DownloadTrace(Files.size(file));
        long start = System.nanoTime();
        if (trace == null) {
            api.downloadTo(target.toFile(), "bench", "example");
        } else {
            trace.start = start;
            api.downloadTo(target.toFile(), "bench", "example", false, trace);
        }
        double time = elapsed(start);
        if (!digest.equals(digest(target))) throw new AssertionError("Bad download");
        if (trace != null) traces.put(trace.snapshot());
        return time;
    }

    private static double elapsed(long start) { return Math.round((System.nanoTime() - start) / 1e4) / 100.0; }

    private static String digest(Path file) throws Exception {
        var sha = MessageDigest.getInstance("SHA-256");
        try (var input = Files.newInputStream(file)) {
            byte[] block = new byte[65536];
            for (int n; (n = input.read(block)) >= 0;) sha.update(block, 0, n);
        }
        return HexFormat.of().formatHex(sha.digest());
    }
}
