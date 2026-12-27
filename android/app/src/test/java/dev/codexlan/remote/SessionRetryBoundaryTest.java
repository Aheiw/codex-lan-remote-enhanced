package dev.codexlan.remote;

import java.net.SocketException;
import java.security.cert.CertPathValidatorException;
import java.security.cert.CertificateException;
import javax.net.ssl.SSLPeerUnverifiedException;
import org.junit.Test;
import static org.junit.Assert.*;

public class SessionRetryBoundaryTest {
    @Test public void networkCallbacksAndHandoverCannotRefillAnExhaustedVpnBudget() {
        ReconnectPolicy policy = new ReconnectPolicy();
        assertTrue(policy.claim(100));
        assertTrue(policy.delayingRestore(3099));
        assertTrue(policy.claim(3100));
        assertTrue(policy.claim(9100));
        assertEquals(30000, policy.cooldownRemaining(10000));
        policy.interrupted("easytier", 11000);
        assertEquals(29000, policy.cooldownRemaining(11000));
        assertFalse(policy.claim(39999));
        assertEquals(1, policy.cooldownRemaining(39999));
        assertEquals(0, policy.cooldownRemaining(40000));
        assertTrue(policy.pending("easytier"));
        assertTrue(policy.claim(40000));
        assertEquals(1, policy.attempts());
    }

    @Test public void duplicateRevocationPreservesBackoffAndManualResetPreservesHandover() {
        ReconnectPolicy policy = new ReconnectPolicy();
        policy.interrupted("natpierce", 100);
        assertTrue(policy.delayingRestore(1599));
        assertTrue(policy.claim(1600));
        policy.interrupted("natpierce", 1800);
        assertFalse(policy.claim(3300));
        assertEquals(1, policy.attempts());
        policy.reset();
        assertTrue(policy.pending("natpierce"));
        assertTrue(policy.claim(3300));
    }

    @Test public void socketWrappersNeverMakeSecurityFailuresResumable() {
        for (Exception denied : new Exception[] {new CertificateException("private"),
                new CertPathValidatorException("private"), new SSLPeerUnverifiedException("private"),
                new javax.net.ssl.SSLHandshakeException("invalid certificate: private"),
                new SecurityException("private"), new RemoteApi.ApiException(401, "private"),
                new RemoteApi.ApiException(403, "private")}) {
            SocketException socket = new SocketException("connection reset");
            socket.initCause(denied);
            assertFalse(ReconnectPolicy.transportFailed(socket));
            assertFalse(ReconnectPolicy.resumeStream(socket, 50000, 0));
            assertFalse(ReconnectPolicy.confirmSilently(socket, 1, true));
            assertFalse(ReconnectPolicy.shouldCheckTunnel(3, "easytier", socket));
            assertFalse(ConnectionFailure.describe(socket).contains("private"));
        }
    }

    @Test public void refusalAndTrustErrorsTakePrecedenceOverOuterTimeoutHints() {
        java.net.SocketTimeoutException timeout = new java.net.SocketTimeoutException("private");
        timeout.initCause(new RemoteApi.ApiException(401, "private"));
        assertTrue(ConnectionFailure.describe(timeout).contains("授权已失效"));
        SocketException socket = new SocketException("connection reset");
        socket.initCause(new CertPathValidatorException("private"));
        assertTrue(ConnectionFailure.describe(socket).contains("证书验证失败"));
    }

    @Test public void racingHttpResponseIsNotAnIntentionalReadCancellation() {
        for (int status : new int[] {401, 403, 429, 503}) {
            RemoteApi.ApiException response = new RemoteApi.ApiException(status, "private");
            assertFalse(ReconnectPolicy.transportFailed(response));
            assertEquals(status == 429 || status == 503, ReconnectPolicy.retryAfterCooldown(response));
        }
    }

    @Test public void retryableDecodingFailuresNeverJustifyTunnelReplacement() {
        for (Exception error : new Exception[] {new java.util.zip.ZipException("bad gzip"),
                new java.io.IOException("invalid frame"), new java.io.InterruptedIOException()}) {
            assertTrue(ReconnectPolicy.retryAfterCooldown(error));
            assertFalse(ReconnectPolicy.linkFailure(error));
            assertFalse(ReconnectPolicy.shouldCheckTunnel(3, "easytier", error));
        }
        assertTrue(ReconnectPolicy.linkFailure(new java.io.EOFException()));
        assertTrue(ReconnectPolicy.linkFailure(new java.net.UnknownHostException()));
        assertTrue(ReconnectPolicy.linkFailure(new java.io.IOException(new SocketException())));
    }
}
