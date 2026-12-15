package dev.codexlan.remote;

/** Shared by the foreground wake-up and the single sync loop. Times use elapsed realtime. */
final class ReconnectPolicy {
    static final int LIMIT = 3;
    synchronized boolean exhausted() { return failures >= LIMIT; }
    synchronized int attempts() { return failures; }
    private long retryAt;
    private int failures;

    synchronized void reset() {
        retryAt = 0;
        failures = 0;
    }

    synchronized boolean claim(long now) {
        if (exhausted() || now < retryAt) return false;
        retryAt = now + Math.min(30000L, 3000L << Math.min(4, failures));
        failures++;
        return true;
    }

    static long lanDelay(int failures) {
        return Math.min(10000L, 650L << Math.max(0, Math.min(4, failures - 1)));
    }

    static boolean transportFailed(Throwable error) {
        boolean network = false;
        boolean handshake = false;
        boolean disconnected = false;
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof RemoteApi.ApiException || cause instanceof java.security.cert.CertificateException
                || cause instanceof javax.net.ssl.SSLPeerUnverifiedException
                || cause instanceof org.json.JSONException) return false;
            if (cause instanceof javax.net.ssl.SSLException) {
                handshake = true;
                String message = String.valueOf(cause.getMessage()).toLowerCase(java.util.Locale.ROOT);
                disconnected |= message.contains("connection reset") || message.contains("connection closed")
                    || message.contains("unexpected eof") || message.contains("end of stream")
                    || message.contains("connection abort") || message.contains("broken pipe")
                    || message.contains("peer closed") || message.contains("terminated the handshake");
            }
            if (cause instanceof java.net.SocketException || cause instanceof java.net.SocketTimeoutException
                || cause instanceof java.io.EOFException) disconnected = true;
            if (cause instanceof java.io.IOException) network = true;
        }
        return network && (!handshake || disconnected);
    }
}
