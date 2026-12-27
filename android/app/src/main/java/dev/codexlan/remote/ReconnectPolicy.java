package dev.codexlan.remote;

/** Shared by the foreground wake-up and the single sync loop. Times use elapsed realtime. */
final class ReconnectPolicy {
    static final int LIMIT = 3;
    synchronized boolean exhausted() { return failures >= LIMIT; }
    synchronized int attempts() { return failures; }
    private long retryAt;
    private long cooldownUntil;
    private int failures;
    private String interruptedMode;
    private long settleUntil;

    synchronized void interrupted(String mode, long now) {
        if (!pending(mode) && !exhausted()) reset();
        interruptedMode = mode;
        // Android can revoke our interface before publishing the replacement VPN.
        settleUntil = now + 1500;
    }

    synchronized boolean pending(String mode) {
        return mode.equals(interruptedMode);
    }

    synchronized boolean settling(String mode, long now) {
        return pending(mode) && now < settleUntil;
    }

    synchronized void clearHandover() {
        interruptedMode = null;
    }

    synchronized void reset() {
        retryAt = 0;
        cooldownUntil = 0;
        failures = 0;
    }

    // Start cooling down only after the last claimed start has actually failed.
    // A network callback can wake the worker early, but cannot replenish this budget.
    synchronized long cooldownRemaining(long now) {
        if (!exhausted()) return 0;
        if (cooldownUntil == 0) cooldownUntil = now + 30000;
        if (now < cooldownUntil) return cooldownUntil - now;
        reset();
        return 0;
    }

    synchronized boolean delayingRestore(long now) {
        return exhausted() || now < retryAt || (interruptedMode != null && now < settleUntil);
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

    // DHCP may precede the first usable relay or direct route by tens of seconds.
    static boolean waitForEasyTier(Exception error, long elapsedMs) {
        return elapsedMs >= 0 && elapsedMs < 45000 && transportFailed(error);
    }

    private static final long[] SYNC_DELAYS = {0, 1000, 3000, 8000, 15000, 30000};

    static long syncDelay(int failures, boolean foreground, boolean busy) {
        long delay = SYNC_DELAYS[Math.max(0, Math.min(failures - 1, SYNC_DELAYS.length - 1))];
        if (busy) delay = Math.max(delay, 3000);
        return foreground ? delay : Math.max(2000, delay);
    }

    static boolean confirmSilently(Exception error, int failures, boolean online) {
        return online && failures == 1 && retryAfterCooldown(error);
    }

    static boolean resumeStream(Exception error, long now, long allowedAt) {
        if (now < allowedAt || !transportFailed(error)) return false;
        return error instanceof java.io.EOFException || error instanceof java.net.SocketException
            || error instanceof java.net.SocketTimeoutException || error instanceof javax.net.ssl.SSLException
            || String.valueOf(error.getMessage()).toLowerCase(java.util.Locale.ROOT).contains("unexpected end of stream");
    }

    // Decoding a bad gzip frame can also throw IOException. A read retry is cheaper than
    // rebuilding a tunnel and does not by itself establish that the network was lost.
    static boolean linkFailure(Exception error) {
        if (!transportFailed(error)) return false;
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof java.net.SocketException || cause instanceof java.net.SocketTimeoutException
                    || cause instanceof java.net.UnknownHostException || cause instanceof java.io.EOFException
                    || cause instanceof javax.net.ssl.SSLException) return true;
        }
        return String.valueOf(error.getMessage()).toLowerCase(java.util.Locale.ROOT).contains("unexpected end of stream");
    }

    static boolean shouldWakePoll(boolean routeChanged, long now, long lastSnapshot) {
        return routeChanged || SessionRecovery.wakeDelay(false, now, lastSnapshot, SessionRecovery.FOREGROUND) == 0;
    }

    static boolean shouldFindLan(int failures, boolean foreground, long now, long lastAttempt) {
        return failures > 1 && (foreground || failures <= LIMIT)
            && (lastAttempt == 0 || now - lastAttempt >= 30000);
    }

    static boolean mayRestore(boolean visible, boolean syncDemand, boolean online, boolean vpnActive) {
        return (visible || syncDemand) && online && !vpnActive;
    }

    static boolean shouldCheckTunnel(int failures, String mode, Exception error) {
        return failures >= LIMIT && NetworkSettings.shouldRestoreVpn(mode, "") && linkFailure(error);
    }

    interface GatewayCheck {
        void probe() throws Exception;
    }

    static boolean confirmedRouteLoss(GatewayCheck check, java.util.function.BooleanSupplier current) {
        for (int attempt = 0; attempt < 2; attempt++) {
            if (!current.getAsBoolean()) return false;
            try {
                check.probe();
                return false;
            } catch (Exception error) {
                if (!linkFailure(error)) return false;
            }
        }
        return current.getAsBoolean();
    }

    static boolean retryAfterCooldown(Exception error) {
        if (error instanceof RemoteApi.ApiException) {
            int status = ((RemoteApi.ApiException) error).status;
            return status == 408 || status == 429 || status >= 500 && status < 600;
        }
        return transportFailed(error);
    }

    static boolean retryUpload(Exception error) {
        if (error instanceof java.io.FileNotFoundException || error instanceof RemoteApi.ApiException http && http.status == 507) return false;
        return error instanceof org.json.JSONException || retryAfterCooldown(error);
    }

    static boolean transportFailed(Throwable error) {
        boolean network = false;
        boolean handshake = false;
        boolean disconnected = false;
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof RemoteApi.ApiException || ConnectionFailure.securityFailure(cause)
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
