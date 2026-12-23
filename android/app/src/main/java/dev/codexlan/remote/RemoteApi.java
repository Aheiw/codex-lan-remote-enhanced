package dev.codexlan.remote;

import org.json.JSONObject;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;

final class RemoteApi {
    private static final String UPLOAD_LOG_TAG = "CodexLAN.Upload";
    private static final long UPLOAD_STALL_NANOS = TimeUnit.SECONDS.toNanos(60);
    private static final class UploadReconnectingException extends java.io.IOException {}
    static final class UploadLease implements AutoCloseable {
        private static final java.util.Map<String, Integer> active = new java.util.HashMap<>();
        private static final Set<String> rebuilding = new java.util.HashSet<>();
        private final String scope;
        private boolean closed;
        private UploadLease(String scope) throws UploadReconnectingException {
            this.scope = scope;
            synchronized (active) {
                if (rebuilding.contains(scope)) throw new UploadReconnectingException();
                active.merge(scope, 1, Integer::sum);
            }
        }
        @Override public void close() {
            synchronized (active) {
                if (closed) return;
                closed = true;
                active.computeIfPresent(scope, (key, count) -> count == 1 ? null : count - 1);
            }
        }
        static boolean contains(String scope) {
            synchronized (active) { return active.containsKey(scope); }
        }
        static boolean rebuild(String scope, java.util.function.BooleanSupplier start) {
            synchronized (active) {
                if (active.containsKey(scope) || !start.getAsBoolean()) return false;
                rebuilding.add(scope);
                return true;
            }
        }
        static void ready(String scope) {
            synchronized (active) { rebuilding.remove(scope); }
        }
    }
    private static final ScheduledThreadPoolExecutor deadlines = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "codex-lan-verification-timeout");
        thread.setDaemon(true);
        return thread;
    });
    static { deadlines.setRemoveOnCancelPolicy(true); }
    static final class ApiException extends Exception {final int status;ApiException(int status,String message){super(message);this.status=status;}}
    static final class UploadException extends Exception {
        final int status;
        UploadException(UploadTrace trace, Exception cause) {
            super((trace.stallTimeout ? "原图发送连续 60 秒无进展，已结束本次连接" : uploadFailure(cause))
                + "\n原因码：" + (trace.stallTimeout ? "LOCAL_SEND_STALL_TIMEOUT" : uploadCauseCode(cause))
                + "\n异常链：" + uploadCauseTypes(cause) + "\n" + trace.summary(), cause);
            status = trace.status;
        }
    }
    static final class UploadTrace {
        enum Stage {
            SOURCE("准备上传"), CONNECT("连接/TLS"), SEND("发送原图"), RECEIPT("等待电脑回执"), VALIDATE("校验回执");
            final String label;
            Stage(String label) { this.label = label; }
        }
        final String target;
        final long expected;
        final long started = System.nanoTime();
        private final long[] times = new long[Stage.values().length];
        private long phaseStarted = started;
        volatile Stage stage = Stage.SOURCE;
        volatile long lastSendProgress = started;
        volatile boolean stallTimeout;
        long sent;
        long read;
        long fileReadNanos;
        long socketWriteNanos;
        long progressNanos;
        long slowestWriteNanos;
        long lastWriteNanos;
        int incompleteWriteBytes;
        boolean cancelRequested;
        boolean threadInterrupted;
        int status = -1;
        UploadTrace(String address, long expected) {
            URI uri = URI.create(address);
            String host = uri.getHost();
            target = (host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host)
                + ":" + (uri.getPort() < 0 ? 443 : uri.getPort());
            this.expected = expected;
        }
        void next(Stage next) {
            long now = System.nanoTime();
            times[stage.ordinal()] += now - phaseStarted;
            phaseStarted = now;
            stage = next;
            if (next == Stage.SEND) lastSendProgress = now;
        }
        boolean sendStalled(long now) { return stage == Stage.SEND && now - lastSendProgress >= UPLOAD_STALL_NANOS; }
        String summary() {
            long now = System.nanoTime();
            long[] elapsed = times.clone();
            elapsed[stage.ordinal()] += now - phaseStarted;
            StringBuilder result = new StringBuilder("目标 ").append(target)
                .append("\n失败阶段：").append(stage.label)
                .append("\n本机写入完成 ").append(sent).append(" / ").append(expected).append(" 字节（计数来自手机）")
                .append("\n本次耗时 ").append(TimeUnit.NANOSECONDS.toMillis(now - started)).append(" ms");
            for (Stage phase : Stage.values()) {
                if (phase.ordinal() > stage.ordinal()) break;
                result.append("；").append(phase.label).append(' ')
                    .append(TimeUnit.NANOSECONDS.toMillis(elapsed[phase.ordinal()])).append(" ms");
            }
            if (stage.ordinal() >= Stage.SEND.ordinal()) {
                result.append("\n原文件实际读取 ").append(read).append(" 字节；读取累计 ")
                    .append(TimeUnit.NANOSECONDS.toMillis(fileReadNanos)).append(" ms；连接写入累计 ")
                    .append(TimeUnit.NANOSECONDS.toMillis(socketWriteNanos)).append(" ms；进度回调累计 ")
                    .append(TimeUnit.NANOSECONDS.toMillis(progressNanos)).append(" ms")
                    .append("\n最长单次写入 ").append(TimeUnit.NANOSECONDS.toMillis(slowestWriteNanos)).append(" ms");
                if (incompleteWriteBytes > 0) {
                    result.append("；中断写入块 ").append(incompleteWriteBytes).append(" 字节，耗时 ")
                        .append(TimeUnit.NANOSECONDS.toMillis(lastWriteNanos)).append(" ms（该块接收量未知）");
                }
            }
            result.append("\n本机取消请求：").append(cancelRequested ? "是" : "否")
                .append("；工作线程中断：").append(threadInterrupted ? "是" : "否")
                .append("；本机发送无进度超时：").append(stallTimeout ? "是" : "否");
            if (status >= 0) result.append("\nHTTP ").append(status);
            return result.toString();
        }
    }
    private static final java.util.regex.Pattern UPLOAD_ERRNO = java.util.regex.Pattern.compile(
        "\\b(ECONNRESET|EPIPE|ETIMEDOUT|ECONNABORTED|ENETRESET|ENETUNREACH|EHOSTUNREACH|ENETDOWN|EHOSTDOWN|EBADF|ENOTCONN|ECONNREFUSED|EINTR)\\b");
    private static java.util.List<Throwable> uploadCauses(Throwable error) {
        java.util.List<Throwable> causes = new java.util.ArrayList<>();
        while (error != null && causes.size() < 8) {
            boolean seen = false;
            for (Throwable prior : causes) if (prior == error) { seen = true; break; }
            if (seen) break;
            causes.add(error);
            error = error.getCause();
        }
        return causes;
    }
    static String uploadCauseCode(Throwable error) {
        java.util.List<Throwable> causes = uploadCauses(error);
        for (Throwable cause : causes) {
            String message = cause.getMessage();
            if (message == null) continue;
            java.util.regex.Matcher errno = UPLOAD_ERRNO.matcher(message.substring(0, Math.min(4096, message.length())));
            if (errno.find()) return errno.group(1);
        }
        for (Throwable cause : causes) {
            if (cause instanceof java.net.SocketTimeoutException) return "SOCKET_TIMEOUT";
        }
        // Only classify known transport phrases; raw messages can contain credentials or file names.
        for (Throwable cause : causes) {
            if (!(cause instanceof java.io.IOException)) continue;
            String message = cause.getMessage();
            if (message == null) continue;
            String lower = message.substring(0, Math.min(4096, message.length())).toLowerCase(java.util.Locale.ROOT);
            if (lower.contains("connection reset")) return "ECONNRESET";
            if (lower.contains("broken pipe")) return "EPIPE";
            if (lower.contains("software caused connection abort")) return "ECONNABORTED";
            if (lower.contains("socket closed") || lower.contains("socket is closed")) return "SOCKET_CLOSED";
            if (lower.contains("network is unreachable")) return "ENETUNREACH";
            if (lower.contains("no route to host")) return "EHOSTUNREACH";
            if (lower.contains("timed out")) return "SOCKET_TIMEOUT";
        }
        for (Throwable cause : causes) {
            if (cause instanceof UploadReconnectingException) return "TUNNEL_RECONNECTING";
            if (cause instanceof java.security.cert.CertificateException) return "CERTIFICATE_ERROR";
            if (cause instanceof java.io.FileNotFoundException) return "SOURCE_NOT_FOUND";
            if (cause instanceof java.net.NoRouteToHostException) return "EHOSTUNREACH";
            if (cause instanceof java.net.ConnectException) return "CONNECT_FAILED";
            if (cause instanceof java.net.UnknownHostException) return "DNS_FAILED";
            if (cause instanceof java.io.InterruptedIOException) return "IO_INTERRUPTED";
            if (cause instanceof org.json.JSONException) return "INVALID_RECEIPT";
            if (cause instanceof ApiException) return "HTTP_" + ((ApiException) cause).status;
        }
        if (error instanceof javax.net.ssl.SSLException) return "TLS_ERROR";
        if (error instanceof java.net.SocketException) return "SOCKET_ERROR";
        if (error instanceof java.io.IOException) return "IO_ERROR";
        return "UNKNOWN";
    }
    private static String uploadCauseTypes(Throwable error) {
        StringBuilder result = new StringBuilder();
        for (Throwable cause : uploadCauses(error)) {
            if (result.length() > 0) result.append(" -> ");
            String name = cause.getClass().getSimpleName();
            result.append(name.matches("[a-zA-Z][a-zA-Z0-9_$]{0,79}") ? name : "Throwable");
        }
        return result.toString();
    }
    private static String uploadFailure(Exception error) {
        if (error instanceof UploadReconnectingException) return "组网连接正在恢复，请稍后重试原图上传";
        if (error instanceof ApiException) {
            switch (((ApiException) error).status) {
                case 401: return "手机授权已失效，请重新配对电脑";
                case 403: return "此聊天未授权上传附件，请检查电脑端授权";
                case 409: case 429: return error.getMessage();
                case 507: return "电脑磁盘空间不足，请释放空间后重试";
                default: return "电脑拒绝了图片上传";
            }
        }
        switch (uploadCauseCode(error)) {
            case "ECONNRESET": return "图片上传连接被重置";
            case "EPIPE": return "图片上传连接已断开，无法继续写入";
            case "ETIMEDOUT": case "SOCKET_TIMEOUT": return "图片上传连接超时";
            case "ECONNABORTED": case "ENETRESET": return "图片上传连接被中止";
            case "ENETUNREACH": case "EHOSTUNREACH": case "ENETDOWN": case "EHOSTDOWN":
                return "电脑地址无法到达，请检查当前组网连接";
            case "EBADF": case "ENOTCONN": case "SOCKET_CLOSED": return "图片上传连接已关闭";
        }
        if (error instanceof javax.net.ssl.SSLException) return "电脑证书验证或加密连接失败";
        if (error instanceof java.net.SocketTimeoutException) return "图片上传连接超时";
        if (error instanceof java.net.ConnectException) return "无法连接电脑的聊天端口";
        if (error instanceof java.net.NoRouteToHostException) return "电脑地址无法到达，请检查当前组网连接";
        if (error instanceof java.net.UnknownHostException) return "电脑地址无法解析";
        if (error instanceof java.io.FileNotFoundException) return "手机上的原文件无法读取，请重新选择";
        if (error instanceof org.json.JSONException) return "电脑未返回有效的上传回执，请检查插件版本";
        if (error instanceof java.io.InterruptedIOException) return "图片上传已中断";
        if (error instanceof java.io.IOException) return "图片上传连接中断（" + error.getClass().getSimpleName() + "）";
        return "图片上传失败（" + error.getClass().getSimpleName() + "）";
    }
    static String uploadResponseMessage(int status, String reason) {
        if (status == 409) {
            return "UPLOAD_ID_IN_PROGRESS".equals(reason)
                ? "相同上传编号仍在处理中，请稍后重试"
                : "上传编号与已有附件冲突，请移除后重新选择原文件";
        }
        if (status == 429) {
            return "UPLOAD_CAPACITY".equals(reason)
                ? "电脑上传通道已满，请稍后重试"
                : "电脑暂时无法接收本次上传，请稍后重试";
        }
        return "电脑拒绝了图片上传";
    }
    private static String safeUploadReason(String value) {
        return value != null && value.matches("[A-Z0-9_-]{1,48}") ? value : "";
    }
    private static String safeUploadServerMessage(String value) {
        if (value == null || value.isEmpty()) return "";
        StringBuilder safe = new StringBuilder();
        for (int offset = 0; offset < value.length();) {
            int codePoint = value.codePointAt(offset);
            offset += Character.charCount(codePoint);
            int type = Character.getType(codePoint);
            if (Character.isISOControl(codePoint) || type == Character.FORMAT) {
                if (safe.length() > 0 && safe.charAt(safe.length() - 1) != ' ') safe.append(' ');
                continue;
            }
            if (Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint)) {
                if (safe.length() > 0 && safe.charAt(safe.length() - 1) != ' ') safe.append(' ');
                continue;
            }
            if (!(Character.isLetterOrDigit(codePoint)
                    || Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN
                    || ".,，。！？!?：;；()（）+-_".indexOf(codePoint) >= 0)) return "";
            if (safe.length() + Character.charCount(codePoint) > 160) break;
            safe.appendCodePoint(codePoint);
        }
        String message = safe.toString().trim().replaceAll("\\s{2,}", " ");
        String lower = message.toLowerCase(java.util.Locale.ROOT);
        if (message.isEmpty() || lower.contains("bearer") || lower.contains("token")
                || lower.contains("password") || lower.contains("secret")
                || lower.matches(".*\\b[0-9a-f]{32,}\\b.*")) return "";
        return message;
    }
    static ApiException uploadError(int status, String responseBody) {
        String reason = "";
        JSONObject body = null;
        try { body = new JSONObject(responseBody); reason = body.optString("reason", ""); }
        catch (org.json.JSONException malformedBody) {}
        reason = safeUploadReason(reason);
        String message = uploadResponseMessage(status, reason);
        if (status == 429 && body != null) {
            if (!"UPLOAD_CAPACITY".equals(reason)) {
                Object serverError = body.opt("error");
                String safeError = safeUploadServerMessage(serverError instanceof String ? (String) serverError : "");
                if (!safeError.isEmpty()) message = safeError;
                if (!reason.isEmpty()) message += "\n电脑端原因码：" + reason;
            }
            org.json.JSONArray activeUploads = body.optJSONArray("activeUploads");
            long oldestIdleMs = 0, largestReceivedBytes = 0;
            int activeCount = 0;
            if ("UPLOAD_CAPACITY".equals(reason) && activeUploads != null) for (int i = 0; i < activeUploads.length(); i++) {
                JSONObject active = activeUploads.optJSONObject(i);
                if (active == null) continue;
                activeCount++;
                oldestIdleMs = Math.max(oldestIdleMs, Math.max(0, active.optLong("idleMs")));
                largestReceivedBytes = Math.max(largestReceivedBytes, Math.max(0, active.optLong("receivedBytes")));
            }
            if (activeCount > 0) {
                message += "\n电脑端接收状态：未结束 " + activeCount + " 条；最久空闲 "
                    + TimeUnit.MILLISECONDS.toSeconds(oldestIdleMs) + " 秒；单条最多已收 "
                    + largestReceivedBytes + " 字节";
            }
        }
        return new ApiException(status, message);
    }
    final String address;
    final String fingerprint;
    volatile String token;
    private final SSLContext ssl;
    private final javax.net.ssl.SSLSocketFactory socketFactory;
    private final javax.net.ssl.HostnameVerifier verifier;
    private final Set<HttpsURLConnection> connections = ConcurrentHashMap.newKeySet();
    private final Object cancellationLock = new Object();
    private boolean retired;
    private static final java.util.concurrent.Executor disconnects =
        java.util.concurrent.Executors.newFixedThreadPool(2, task -> {
            Thread thread = new Thread(task, "codex-read-disconnect");
            thread.setDaemon(true);
            return thread;
        });
    private final java.util.concurrent.atomic.AtomicLong cancellationGeneration = new java.util.concurrent.atomic.AtomicLong();
    RemoteApi(String address, String fingerprint, String token) throws Exception {
        URI uri = new URI(address.trim());
        if (!"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null || !(uri.getPath().isEmpty() || uri.getPath().equals("/"))) throw new Exception("请输入 https://电脑IP:端口");
        this.address = address.trim().replaceAll("/+$", "");
        this.fingerprint = fingerprint.replace(":", "").replaceAll("\\s", "").toLowerCase(java.util.Locale.ROOT);
        if (!this.fingerprint.matches("[a-f0-9]{64}")) throw new Exception("证书指纹应为 64 位十六进制字符");
        this.token = token;
        ssl = SSLContext.getInstance("TLS");
        ssl.init(null, new TrustManager[] { new X509TrustManager() {
            public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            public void checkClientTrusted(X509Certificate[] chain, String auth) throws java.security.cert.CertificateException { throw new java.security.cert.CertificateException("仅支持服务端证书"); }
            public void checkServerTrusted(X509Certificate[] chain, String auth) throws java.security.cert.CertificateException {
                try {
                    if (chain == null || chain.length == 0) throw new Exception();
                    chain[0].checkValidity();
                    if (!matches(chain[0])) throw new Exception();
                } catch (Exception error) { throw new java.security.cert.CertificateException("电脑证书与配对指纹不符或已过期"); }
            }
        } }, new java.security.SecureRandom());
        socketFactory=ssl.getSocketFactory();
        verifier=(host,session)->{try{return matches(session.getPeerCertificates()[0]);}catch(Exception e){return false;}};
    }
    private RemoteApi(RemoteApi owner){address=owner.address;fingerprint=owner.fingerprint;token=owner.token;ssl=owner.ssl;socketFactory=owner.socketFactory;verifier=owner.verifier;}
    // Share TLS sessions and connection-pool identity, with independent cancellation.
    RemoteApi readChannel(){return new RemoteApi(this);}
    // The UI and background service create separate API owners for the same desktop.
    private String uploadScope() { return fingerprint + "\n" + address; }
    UploadLease beginUpload() throws java.io.IOException { return new UploadLease(uploadScope()); }
    boolean hasActiveUploads() { return UploadLease.contains(uploadScope()); }
    boolean rebuildWhenUploadsIdle(java.util.function.BooleanSupplier start) { return UploadLease.rebuild(uploadScope(), start); }
    void uploadNetworkReady() { UploadLease.ready(uploadScope()); }
    javax.net.ssl.SSLSocket openLiveSync() throws Exception {
        String host = new URI(address).getHost();
        javax.net.ssl.SSLSocket socket = (javax.net.ssl.SSLSocket) socketFactory.createSocket();
        try {
            socket.connect(new java.net.InetSocketAddress(host, 15984), 6000);
            socket.setSoTimeout(10000);
            socket.startHandshake();
            socket.setSoTimeout(180000);
            return socket;
        } catch (Exception error) {
            socket.close();
            throw error;
        }
    }
    private boolean matches(java.security.cert.Certificate cert) throws Exception {
        byte[] expected = new byte[32];
        for (int i = 0; i < 32; i++) expected[i] = (byte) Integer.parseInt(fingerprint.substring(i * 2, i * 2 + 2), 16);
        return MessageDigest.isEqual(expected, MessageDigest.getInstance("SHA-256").digest(cert.getEncoded()));
    }
    JSONObject call(String method, String path, JSONObject body, String operationId) throws Exception {
        return call(method,path,body,operationId,8000,30000);
    }
    JSONObject call(String method, String path, JSONObject body, String operationId,int connectTimeout,int readTimeout) throws Exception {
        return call(method, path, body, operationId, connectTimeout, readTimeout, 0);
    }
    JSONObject probe(String path, int remainingMs) throws Exception {
        return call("GET", path, null, null, Math.min(3000, remainingMs), Math.min(5000, remainingMs), remainingMs);
    }
    private java.io.DataInputStream frames;
    private HttpsURLConnection streamConnection;
    boolean streaming() { return frames != null; }

    static JSONObject readFrame(java.io.DataInputStream input) throws Exception {
        int length = input.readInt();
        if (length == 0) return null;
        if (length < 0 || length > 9 * 1024 * 1024) throw new java.io.IOException("无效同步帧");
        byte[] data = new byte[length];
        input.readFully(data);
        try (InputStream gzip = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(data))) {
            ByteArrayOutputStream result = new ByteArrayOutputStream();
            byte[] block = new byte[8192];
            int count;
            while ((count = gzip.read(block)) != -1) {
                if (result.size() + count > 8 * 1024 * 1024) throw new java.io.IOException("同步帧过大");
                result.write(block, 0, count);
            }
            return new JSONObject(result.toString("UTF-8"));
        }
    }

    JSONObject readState(String after, boolean offerStream) throws Exception {
        if (frames != null) {
            ScheduledFuture<?> deadline = deadlines.schedule(() -> retireReadChannel(), 30, TimeUnit.SECONDS);
            try { return readFrame(frames); }
            finally { deadline.cancel(false); }
        }
        // A normal gateway poll can wait 20s. Bound the entire response, including a stalled body.
        boolean longPoll = !after.isEmpty();
        String streamAfter = offerStream && !after.isEmpty() ? "&after=" + after : "";
        return call("GET", "/v1/state?delta=1" + (offerStream ? "&stream=1" + streamAfter : longPoll ? "&after=" + after : ""),
            null, null, 4000, longPoll || offerStream ? 26000 : 12000, longPoll && !offerStream ? 30000 : 45000);
    }
    private JSONObject call(String method, String path, JSONObject body, String operationId, int connectTimeout,
                            int readTimeout, int totalTimeout) throws Exception {
        HttpsURLConnection connection = (HttpsURLConnection) new URL(address + path).openConnection();
        long requestStarted = System.nanoTime();
        int status = -1;
        Exception requestFailure = null;
        String requestStage = "connect";
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(totalTimeout);
        // A read timeout alone is reset by every chunk of a slow response.
        ScheduledFuture<?> timeout = totalTimeout > 0
            ? deadlines.schedule(connection::disconnect, totalTimeout, TimeUnit.MILLISECONDS) : null;
        try {
            synchronized (cancellationLock) {
                if (retired) throw new java.io.InterruptedIOException();
                connections.add(connection);
            }
            if (timeout != null && Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException();
            connection.setSSLSocketFactory(socketFactory);
            // Identity is the explicitly pinned certificate; IP addresses may change across networks.
            connection.setHostnameVerifier(verifier);
            connection.setConnectTimeout(connectTimeout); connection.setReadTimeout(readTimeout); connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod(method); connection.setRequestProperty("Accept", "application/json");
            if (token != null && !token.isEmpty()) connection.setRequestProperty("Authorization", "Bearer " + token);
            if (operationId != null) connection.setRequestProperty("Idempotency-Key", operationId);
            if (body != null) {
                requestStage = "write";
                byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                connection.setDoOutput(true); connection.setRequestProperty("Content-Type", "application/json"); connection.setFixedLengthStreamingMode(bytes.length);
                try (java.io.OutputStream out = connection.getOutputStream()) { out.write(bytes); }
            }
            requestStage = "response";
            status = connection.getResponseCode();
            InputStream input = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
            if (input == null) throw new Exception("电脑未返回数据（" + status + "）");
            requestStage = "read";
            if (status == 200 && (path.equals("/v1/state?delta=1&stream=1")
                    || path.startsWith("/v1/state?delta=1&stream=1&after="))
                    && "application/x-codex-state-v1".equals(connection.getContentType())) {
                frames = new java.io.DataInputStream(input);
                JSONObject first = readFrame(frames);
                boolean full = first != null && "full".equals(first.optString("sync"));
                boolean resumed = first != null && "delta".equals(first.optString("sync"))
                    && first.has("baseVersion");
                if (!full && !resumed) throw new java.io.IOException("缺少初始状态");
                streamConnection = connection;
                requestStage = "complete";
                return first;
            }
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (input) {
                byte[] buffer = new byte[8192]; int read;
                while ((read = input.read(buffer)) != -1) {
                    if (timeout != null && System.nanoTime() >= deadline) throw new java.net.SocketTimeoutException();
                    if (bytes.size() + read > 8 * 1024 * 1024) throw new Exception("返回内容过大");
                    bytes.write(buffer, 0, read);
                }
            }
            if (timeout != null && System.nanoTime() >= deadline) throw new java.net.SocketTimeoutException();
            requestStage = "parse";
            JSONObject result = new JSONObject(bytes.toString("UTF-8"));
            if (status != 200) throw new ApiException(status,result.optString("error", "请求失败（" + status + "）"));
            requestStage = "complete";
            return result;
        } catch (java.io.IOException failure) {
            if (timeout != null && System.nanoTime() >= deadline && !(failure instanceof javax.net.ssl.SSLException)) {
                requestFailure = new java.net.SocketTimeoutException();
                throw requestFailure;
            }
            requestFailure = failure;
            throw failure;
        } catch (Exception failure) {
            requestFailure = failure;
            throw failure;
        } finally {
            Diagnostics.recordRequest(
                method,
                path,
                requestStage,
                status,
                requestOutcome(status, requestFailure),
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - requestStarted)
            );
            if (timeout != null) timeout.cancel(false);
            if (streamConnection != connection) {
                connections.remove(connection);
                connection.disconnect();
            }
        }
    }

    private static String requestOutcome(int status, Exception failure) {
        if (status >= 400) return "http_" + status;
        if (failure == null) return "ok";
        if (failure instanceof java.net.SocketTimeoutException) return "socket_timeout";
        if (failure instanceof java.net.ConnectException) return "connect_failed";
        if (failure instanceof java.net.UnknownHostException) return "dns_failed";
        if (failure instanceof javax.net.ssl.SSLException
            || failure instanceof java.security.cert.CertificateException) return "tls_failed";
        if (failure instanceof org.json.JSONException) return "invalid_json";
        if (failure instanceof java.io.InterruptedIOException) return "io_interrupted";
        if (failure instanceof java.io.IOException) return "io_failed";
        return "request_failed";
    }
    void downloadTo(java.io.File target,String threadId,String id) throws Exception {
        downloadTo(target, threadId, id, false);
    }
    void downloadTo(java.io.File target,String threadId,String id,boolean draft) throws Exception {
        downloadTo(target, threadId, id, draft, (received, total) -> {});
    }
    interface DownloadProgress {
        void update(long received, long total);
    }
    void downloadTo(java.io.File target, String threadId, String id, boolean draft, DownloadProgress progress) throws Exception {
        downloadTo(target,threadId,id,draft,progress,"");
    }
    void downloadTo(java.io.File target,String threadId,String id,boolean draft,DownloadProgress progress,String suffix)throws Exception{
        String path="/v1/file?threadId="+java.net.URLEncoder.encode(threadId,"UTF-8")+"&id="+java.net.URLEncoder.encode(id,"UTF-8")+(draft?"&draft=1":"")+suffix;
        java.io.File marker=new java.io.File(target.getPath()+".etag");
        String tag=marker.isFile()?new String(java.nio.file.Files.readAllBytes(marker.toPath()),java.nio.charset.StandardCharsets.UTF_8):"";
        long offset=tag.isEmpty()?0:target.length();
        HttpsURLConnection connection=(HttpsURLConnection)new URL(address+path).openConnection();connections.add(connection);
        try{
            connection.setSSLSocketFactory(socketFactory);connection.setHostnameVerifier(verifier);connection.setInstanceFollowRedirects(false);connection.setConnectTimeout(8000);connection.setReadTimeout(60000);connection.setRequestProperty("Authorization","Bearer "+token);
            if(offset>0){
                connection.setRequestProperty("Range","bytes="+offset+"-");
                connection.setRequestProperty("If-Range",tag);
            }
            int status=connection.getResponseCode();
            if(status==416){marker.delete();throw new java.io.IOException("下载断点已失效");}
            if(status==429||status>=500)throw new java.io.IOException("文件服务忙，请稍后重试");
            if(status!=200&&status!=206)throw new ApiException(status,"文件读取失败 ("+status+")");
            String responseTag=connection.getHeaderField("ETag");
            if(status==206&&(!tag.equals(responseTag)||!String.valueOf(connection.getHeaderField("Content-Range")).startsWith("bytes "+offset+"-"))){
                marker.delete();throw new java.io.IOException("下载断点不匹配");
            }
            long received=status==206?offset:0,expected=connection.getContentLengthLong();
            if(expected>=0)expected+=received;
            progress.update(received, expected);
            try (InputStream input = connection.getInputStream(); java.io.OutputStream output = new java.io.FileOutputStream(target,status==206)) {
                if(responseTag!=null&&!draft)java.nio.file.Files.write(marker.toPath(),responseTag.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                else marker.delete();
                byte[] block = new byte[65536];
                int count;
                while ((count = input.read(block)) != -1) {
                    if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException();
                    output.write(block, 0, count);
                    received += count;
                    progress.update(received, expected);
                }
            }
            if(expected>=0&&received!=expected)throw new java.io.IOException("文件下载不完整，请重试");
            marker.delete();
        }finally{connections.remove(connection);connection.disconnect();}
    }
    // Poll, catalog and usage channels are single-use. Retire synchronously so
    // a racing follow-up call cannot start, but close TLS sockets off the UI.
    void retireReadChannel() {
        retireReadChannel(disconnects);
    }
    void retireReadChannel(java.util.concurrent.Executor executor) {
        Set<HttpsURLConnection> active;
        synchronized (cancellationLock) {
            if (retired) return;
            retired = true;
            active = new java.util.HashSet<>(connections);
        }
        for (HttpsURLConnection connection : active) executor.execute(connection::disconnect);
    }
    void cancel() {
        Set<HttpsURLConnection> active;
        synchronized (cancellationLock) {
            cancellationGeneration.incrementAndGet();
            active = new java.util.HashSet<>(connections);
        }
        for (HttpsURLConnection connection : active) connection.disconnect();
    }
    void registerUploadConnection(HttpsURLConnection connection, long cancellationAtStart)
            throws java.io.InterruptedIOException {
        synchronized (cancellationLock) {
            if (cancellationGeneration.get() != cancellationAtStart) {
                throw new java.io.InterruptedIOException();
            }
            connections.add(connection);
        }
    }
    static void writeUpload(InputStream input, java.io.OutputStream output, UploadTrace trace,
                            java.util.function.LongConsumer progress) throws java.io.IOException {
        byte[] block = new byte[65536];
        while (true) {
            int count;
            long began = System.nanoTime();
            try { count = input.read(block); }
            finally { trace.fileReadNanos += System.nanoTime() - began; }
            if (count == -1) break;
            trace.read += count;
            if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException();
            trace.incompleteWriteBytes = count;
            began = System.nanoTime();
            try {
                output.write(block, 0, count);
                trace.sent += count;
                trace.lastSendProgress = System.nanoTime();
                trace.incompleteWriteBytes = 0;
            } finally {
                long elapsed = System.nanoTime() - began;
                trace.socketWriteNanos += elapsed;
                trace.lastWriteNanos = elapsed;
                trace.slowestWriteNanos = Math.max(trace.slowestWriteNanos, elapsed);
            }
            began = System.nanoTime();
            try { progress.accept(trace.sent); }
            finally { trace.progressNanos += System.nanoTime() - began; }
        }
    }
    JSONObject upload(java.io.File file,String thread,String name,String mime,String uploadId,java.util.function.LongConsumer progress)throws Exception{
        return upload(file,thread,name,mime,uploadId,cancellationToken(),progress);
    }
    long cancellationToken() { return cancellationGeneration.get(); }
    JSONObject upload(java.io.File file,String thread,String name,String mime,String uploadId,long cancellationAtStart,java.util.function.LongConsumer progress)throws Exception{
        UploadTrace trace = new UploadTrace(address, file.length());
        String path="/v1/upload?threadId="+java.net.URLEncoder.encode(thread,"UTF-8")+"&name="+java.net.URLEncoder.encode(name,"UTF-8")+"&mime="+java.net.URLEncoder.encode(mime,"UTF-8");
        HttpsURLConnection connection=null;
        ScheduledFuture<?> stallWatch = null;
        try(UploadLease ignored=beginUpload()){
            if(cancellationGeneration.get() != cancellationAtStart) throw new java.io.InterruptedIOException();
            connection=(HttpsURLConnection)new URL(address+path).openConnection();registerUploadConnection(connection,cancellationAtStart);
            connection.setSSLSocketFactory(socketFactory);connection.setHostnameVerifier(verifier);connection.setInstanceFollowRedirects(false);connection.setConnectTimeout(8000);connection.setReadTimeout(180000);
            connection.setRequestMethod("POST");connection.setRequestProperty("Authorization","Bearer "+token);connection.setRequestProperty("Content-Type","application/octet-stream");connection.setRequestProperty("Idempotency-Key",uploadId);connection.setDoOutput(true);connection.setFixedLengthStreamingMode(file.length());
            try(java.io.InputStream input=new java.io.FileInputStream(file)){
                trace.next(UploadTrace.Stage.CONNECT);
                try(java.io.OutputStream output=connection.getOutputStream()){
                    if(cancellationGeneration.get() != cancellationAtStart) throw new java.io.InterruptedIOException();
                    trace.next(UploadTrace.Stage.SEND);
                    HttpsURLConnection sending = connection;
                    stallWatch = deadlines.scheduleWithFixedDelay(() -> {
                        if (!trace.stallTimeout && trace.sendStalled(System.nanoTime())) {
                            trace.stallTimeout = true;
                            sending.disconnect();
                        }
                    }, 5, 5, TimeUnit.SECONDS);
                    writeUpload(input, output, trace, progress);
                }
            }
            trace.next(UploadTrace.Stage.RECEIPT);
            int status=connection.getResponseCode();trace.status=status;InputStream input=status>=400?connection.getErrorStream():connection.getInputStream();if(input==null)throw new ApiException(status,"电脑未返回上传结果");ByteArrayOutputStream bytes=new ByteArrayOutputStream();
            try(input){byte[] block=new byte[4096];int count;while((count=input.read(block))!=-1){if(bytes.size()+count>65536)throw new Exception("上传回执过大");bytes.write(block,0,count);}}
            trace.next(UploadTrace.Stage.VALIDATE);
            String responseBody=bytes.toString("UTF-8");
            if(status!=200)throw uploadError(status,responseBody);
            JSONObject result=new JSONObject(responseBody).getJSONObject("file");
            Diagnostics.recordUpload(file.length(),0,System.nanoTime()-trace.started,0);
            return result;
        }catch(Exception error){
            trace.cancelRequested = cancellationGeneration.get() != cancellationAtStart;
            trace.threadInterrupted = Thread.currentThread().isInterrupted();
            UploadException diagnostic=new UploadException(trace,error);
            android.util.Log.w(UPLOAD_LOG_TAG, diagnostic.getMessage());
            throw diagnostic;
        }finally{if(stallWatch!=null)stallWatch.cancel(false);if(connection!=null){connections.remove(connection);connection.disconnect();}}
    }
    interface ChunkProgress { void update(long bytes,int retries); }
    JSONObject uploadResumable(java.io.File file,String thread,String name,String mime,String uploadId,String knownDigest,
                               long cancellationAtStart,ChunkProgress progress)throws Exception {
        final int chunkSize=1048576;
        final long total = file.length();
        final long startedNanos=System.nanoTime();
        java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
        if(knownDigest.isEmpty())try (InputStream input = new java.io.FileInputStream(file)) {
            byte[] block = new byte[65536]; int count;
            while ((count = input.read(block)) != -1) {
                if(cancellationToken()!=cancellationAtStart)throw new java.io.InterruptedIOException();
                digest.update(block,0,count);
            }
        }
        final String sha256 = knownDigest.isEmpty()?hexDigest(digest.digest()):knownDigest;
        String path = "/v1/upload/chunk?threadId=" + java.net.URLEncoder.encode(thread,"UTF-8")
                    + "&name=" + java.net.URLEncoder.encode(name,"UTF-8")
                    + "&mime=" + java.net.URLEncoder.encode(mime,"UTF-8")
                    + "&key=" + java.net.URLEncoder.encode(uploadId,"UTF-8");
        // Zero is a valid starting point and must survive status checks after retries.
        long offset=0, initialOffset=-1;
        int retries=0,failures=0,width=1;
        boolean query=true;
        var pool=java.util.concurrent.Executors.newFixedThreadPool(2);
        try(UploadLease ignored=beginUpload()){
            while(true){
                if(cancellationToken()!=cancellationAtStart)throw new java.io.InterruptedIOException();
                try{
                    if(query){
                        JSONObject status=call("GET",path,null,null,8000,15000);
                        if(status.has("digest")&&!sha256.equals(status.optString("digest")))throw new ApiException(409,"文件内容已变化，请重新选择");
                        if(status.optBoolean("done")){
                            JSONObject receipt=status.getJSONObject("file");
                            if(initialOffset>=0)Diagnostics.recordUpload(total,initialOffset,System.nanoTime()-startedNanos,retries);
                            return receipt;
                        }
                        offset=status.getLong("offset");
                        if(offset<0||offset>total||(total>0&&offset==total))throw new java.io.IOException("断点无效");
                        if(initialOffset<0)initialOffset=offset;
                        progress.update(offset,retries);
                        query=false;
                    }
                    long start=System.nanoTime(),before=offset;
                    java.util.concurrent.atomic.AtomicLong sent=new java.util.concurrent.atomic.AtomicLong(offset);
                    int retryCount=retries;
                    java.util.List<java.util.concurrent.Callable<JSONObject>> parts=new java.util.ArrayList<>();
                    for(int i=0;i<width;i++){
                        long at=offset+(long)i*chunkSize;
                        if(i>0&&at>=total)break;
                        int length=(int)Math.min(chunkSize,total-at);
                        parts.add(()->sendChunk(file,path,uploadId,sha256,total,at,length,cancellationAtStart,
                            bytes->progress.update(sent.addAndGet(bytes),retryCount)));
                    }
                    for(var result:pool.invokeAll(parts)){
                        JSONObject value;
                        try{value=result.get();}catch(java.util.concurrent.ExecutionException error){
                            if(error.getCause() instanceof Exception cause)throw cause;
                            throw error;
                        }
                        if(value.optBoolean("done")){
                            JSONObject receipt=value.getJSONObject("file");
                            Diagnostics.recordUpload(total,initialOffset,System.nanoTime()-startedNanos,retries);
                            return receipt;
                        }
                        offset=Math.max(offset,value.getLong("offset"));
                    }
                    if(offset<=before||offset>=total)throw new java.io.IOException("电脑返回了无效上传偏移");
                    long elapsedMs=Math.max(1,(System.nanoTime()-start)/1000000);
                    width=(offset-before)*1000/elapsedMs>=128*1024?2:1;
                    progress.update(offset,retries);
                    failures=0;
                }catch(Exception error){
                    if(cancellationToken()!=cancellationAtStart||error instanceof InterruptedException)throw new java.io.InterruptedIOException();
                    if(error instanceof ApiException http&&http.status<500&&http.status!=429){
                        if(http.status==404)return upload(file,thread,name,mime,uploadId,cancellationAtStart,bytes->progress.update(bytes,0));
                        throw error;
                    }
                    if(++failures>4)throw error;
                    query=true;width=1;progress.update(offset,++retries);
                    Thread.sleep(500L<< (failures-1));
                }
            }
        }finally{pool.shutdownNow();}
    }
    private JSONObject sendChunk(java.io.File file,String path,String uploadId,String sha256,long total,long offset,
                                 int length,long cancellationAtStart,java.util.function.LongConsumer progress)throws Exception{
                long started=System.nanoTime();
                int status=-1;
                String stage="connect";
                HttpsURLConnection connection = (HttpsURLConnection)new URL(address + path).openConnection();
                registerUploadConnection(connection, cancellationAtStart);
                ScheduledFuture<?> timeout=deadlines.schedule(connection::disconnect,100,java.util.concurrent.TimeUnit.SECONDS);
                try {
                    connection.setInstanceFollowRedirects(false);
                    connection.setSSLSocketFactory(socketFactory); connection.setHostnameVerifier(verifier);
                    connection.setConnectTimeout(8000); connection.setReadTimeout(90000);
                    connection.setRequestMethod("POST"); connection.setDoOutput(true);
                    connection.setFixedLengthStreamingMode(length);
                    connection.setRequestProperty("Authorization","Bearer "+token);
                    connection.setRequestProperty("Content-Type","application/octet-stream");
                    connection.setRequestProperty("Idempotency-Key",uploadId);
                    connection.setRequestProperty("Upload-Length",String.valueOf(total));
                    connection.setRequestProperty("Upload-Offset",String.valueOf(offset));
                    connection.setRequestProperty("Upload-SHA256",sha256);
                    try (java.io.RandomAccessFile input = new java.io.RandomAccessFile(file,"r");
                         java.io.OutputStream output = connection.getOutputStream()) {
                        stage="write";input.seek(offset);
                        byte[] block = new byte[65536]; int left=length;
                        while(left>0){
                            if(cancellationToken()!=cancellationAtStart)throw new java.io.InterruptedIOException();
                            int count=input.read(block,0,Math.min(block.length,left));
                            if(count<0)throw new java.io.EOFException();
                            output.write(block,0,count);left-=count;progress.accept(count);
                        }
                    }
                    stage="response";status=connection.getResponseCode();
                    InputStream input=status>=400?connection.getErrorStream():connection.getInputStream();
                    if(input==null)throw new ApiException(status,"电脑未返回上传结果");
                    ByteArrayOutputStream bytes=new ByteArrayOutputStream();
                    try(input){byte[] block=new byte[4096];int count;while((count=input.read(block))!=-1)bytes.write(block,0,count);}
                    if(status!=200)throw uploadError(status,bytes.toString("UTF-8"));
                    stage="parse";return new JSONObject(bytes.toString("UTF-8"));
                }catch(Exception failure){
                    Diagnostics.recordRequest("POST","/v1/upload/chunk",stage,status,requestOutcome(status,failure),(System.nanoTime()-started)/1000000);
                    throw failure;
                }finally{timeout.cancel(false);connections.remove(connection);connection.disconnect();}
    }
    static String hexDigest(byte[] bytes) {
        StringBuilder result=new StringBuilder(bytes.length*2);
        for(byte value:bytes)result.append(String.format(java.util.Locale.ROOT,"%02x",value&255));
        return result.toString();
    }
}
