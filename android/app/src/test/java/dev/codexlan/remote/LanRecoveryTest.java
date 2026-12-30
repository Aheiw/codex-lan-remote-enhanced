package dev.codexlan.remote;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import static org.junit.Assert.*;

public class LanRecoveryTest {
    private static RemoteApi client(String host) throws Exception {
        return new RemoteApi("https://"+host+":9443", "a".repeat(64), "test");
    }

    private static void assertRetired(RemoteApi api) throws Exception {
        var connection=(javax.net.ssl.HttpsURLConnection)new java.net.URL(api.address).openConnection();
        assertThrows(InterruptedIOException.class,()->api.registerConnection(connection,api.cancellationToken()));
    }

    @Test public void onlyRecoveryWithoutAMatchingReplyExtendsDiscovery() {
        assertEquals(3500, LanDiscovery.searchLimitMs(false, false));
        assertEquals(3500, LanDiscovery.searchLimitMs(false, true));
        assertEquals(3500, LanDiscovery.searchLimitMs(true, true));
        assertEquals(5000, LanDiscovery.searchLimitMs(true, false));
        assertEquals(4500, LanDiscovery.nextBroadcastMs(3080, true));
        assertTrue(LanDiscovery.nextBroadcastMs(4500, true) >= LanDiscovery.searchLimitMs(true, false));
    }

    @Test public void recoveryCanDiscoverAChangedAddressAfterTheDesktopAdapterPoll() throws Exception {
        var moved = client("192.168.1.7");
        var checks = new AtomicInteger();
        var broadcasts = new java.util.ArrayList<Long>();
        var winner = LanRecovery.race(List.of("192.168.1.2"), "192.168.1.2", found -> {
            for (long ms = 0; ms < LanDiscovery.searchLimitMs(true, false); ms = LanDiscovery.nextBroadcastMs(ms, true)) {
                broadcasts.add(ms);
                if (ms >= 4200) {
                    found.accept("192.168.1.7");
                    found.accept("192.168.1.7");
                    break;
                }
            }
        }, address -> "192.168.1.7".equals(address) ? moved : null,
            (api, deadline) -> checks.incrementAndGet(), () -> true, 6000);
        assertSame(moved, winner);
        assertEquals(List.of(0L, 1000L, 2000L, 3000L, 4500L), broadcasts);
        assertEquals(1, checks.get());
    }

    @Test public void failedAddressNeedsAFreshBeaconAndSessionCheckBeforeReuse() throws Exception {
        var same=client("same");
        var saved=List.of("same","same");
        var checks=new AtomicInteger();
        LanRecovery.Verification verify=(api,deadline)->checks.incrementAndGet();
        assertNull(LanRecovery.race(saved,"same",found -> {},name -> same,verify,()->true,5000));
        assertEquals(0,checks.get());
        LanRecovery.Discovery beacon=found -> {found.accept("same");found.accept("same");};
        assertNull(LanRecovery.race(saved,"same",beacon,name -> same,(api,deadline)->{
            checks.incrementAndGet();
            throw new RemoteApi.ApiException(401,"denied");
        },()->true,5000));
        assertEquals(1,checks.get());
        assertSame(same,LanRecovery.race(saved,"same",beacon,name -> same,verify,()->true,5000));
        assertEquals(2,checks.get());
    }

    @Test public void discoveredAddressWinsBeforeSlowSavedRouteAndSearchFinish() throws Exception {
        var old=client("old");
        var fresh=client("fresh");
        var started=new CountDownLatch(1);
        var cancelled=new CountDownLatch(2);
        var never=new CountDownLatch(1);
        var winner=LanRecovery.race(List.of("old","another"), null, found -> {
            try {
                started.await();
                found.accept("fresh");
                never.await();
            } finally { cancelled.countDown(); }
        }, name -> name.equals("old") ? old : name.equals("fresh") ? fresh : client(name), (api,deadline) -> {
            if(api==old) {
                // Only a still-running probe is retired when the new route wins.
                // Let cancellation end it even if the test worker was descheduled.
                started.countDown();
                try { never.await(); }
                finally { cancelled.countDown(); }
            }
            if(api!=fresh) throw new IOException();
        }, () -> true, 5000);
        assertSame(fresh,winner);
        assertTrue(cancelled.await(3,TimeUnit.SECONDS));
        assertRetired(old);
    }

    @Test public void retriesAreBoundedAndDuplicateAddressesAreVerifiedOnce() throws Exception {
        var pending=new AtomicInteger();
        var peak=new AtomicInteger();
        var attempts=new AtomicInteger();
        var firstPair=new CountDownLatch(2);
        var result=LanRecovery.race(List.of("one","one","two","invalid","tunnel","three"), null, found -> {
            found.accept("one");
            found.accept("four");
            throw new IOException("broadcast unavailable");
        }, address -> {
            if(address.equals("invalid"))throw new IllegalArgumentException();
            return address.equals("tunnel") ? null : client(address);
        }, (api,deadline) -> {
            attempts.incrementAndGet();
            peak.accumulateAndGet(pending.incrementAndGet(),Math::max);
            firstPair.countDown();
            try { firstPair.await(); }
            finally { pending.decrementAndGet(); }
            throw new RemoteApi.ApiException(401,"denied");
        }, () -> true, 5000);
        assertNull(result);
        assertEquals(2,peak.get());
        assertEquals(4,attempts.get());
    }

    @Test public void ignoredWhenRouteChangesEvenIfVerificationSucceeds() throws Exception {
        var current=new AtomicBoolean(true);
        var calls=new AtomicInteger();
        var selected=LanRecovery.race(List.of("saved"),null,found -> {},LanRecoveryTest::client,(api,deadline) -> {
            calls.incrementAndGet();
            current.set(false);
        }, current::get,5000);
        assertNull(selected);
        assertEquals(1,calls.get());
        assertNull(LanRecovery.race(List.of("saved"),null,found -> {},LanRecoveryTest::client,
            (api,deadline) -> calls.incrementAndGet(), current::get,5000));
        assertEquals(1,calls.get());
    }

    @Test public void discoveryCannotHoldRecoveryPastTheBudget() throws Exception {
        var cancelled=new CountDownLatch(1);
        var saved=client("saved");
        assertNull(LanRecovery.race(List.of("saved"),null,found -> new CountDownLatch(1).await(),name -> saved,
            (api,deadline) -> {
                try { new CountDownLatch(1).await(); }
                catch(InterruptedException stopped) { cancelled.countDown(); }
            }, () -> true,500));
        assertTrue(cancelled.await(3,TimeUnit.SECONDS));
        assertRetired(saved);
    }
}
