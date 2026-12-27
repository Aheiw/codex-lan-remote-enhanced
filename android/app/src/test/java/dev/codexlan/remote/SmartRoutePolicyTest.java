package dev.codexlan.remote;

import dev.codexlan.remote.SmartRoutePolicy.Link;
import dev.codexlan.remote.SmartRoutePolicy.Session;
import dev.codexlan.remote.SmartRoutePolicy.Target;
import org.junit.Test;
import static org.junit.Assert.*;

public class SmartRoutePolicyTest {
    private static final Session IDLE = new Session(true, true, false, false, false, false);

    @Test public void onlyConfirmedLanTransportLossMayUseEasyTier() {
        assertEquals(Target.NONE, IDLE.target("lan", Link.HEALTHY));
        assertEquals(Target.NONE, IDLE.target("lan", Link.BLOCKED));
        assertEquals(Target.NONE, IDLE.target("lan", null));
        assertEquals(Target.EASYTIER, IDLE.target("lan", Link.TRANSPORT_LOST));
    }

    @Test public void vpnCallbackDoesNotAuthorizeNewTrialsOrOverrideCurrentGuards() {
        assertEquals(Target.NONE, IDLE.target("lan", Link.PROBE_ONLY));
        assertEquals(Target.EASYTIER, IDLE.target("lan", Link.PROBE_ONLY, true));
        assertEquals(Target.NONE, IDLE.target("easytier", Link.PROBE_ONLY, true));
        assertEquals(Target.NONE, IDLE.target("natpierce", Link.PROBE_ONLY, true));
        assertEquals(Target.NONE, IDLE.target("lan", Link.HEALTHY, true));
        assertEquals(Target.NONE, IDLE.target("lan", Link.BLOCKED, true));
        assertEquals(Target.NONE, new Session(true,true,false,false,false,true).target("lan", Link.PROBE_ONLY, true));
    }

    @Test public void preferLanEvenWhenEasyTierIsHealthyButNeverBypassABlockedSession() {
        assertEquals(Target.LAN, IDLE.target("easytier", Link.HEALTHY));
        assertEquals(Target.LAN, IDLE.target("easytier", Link.TRANSPORT_LOST));
        assertEquals(Target.NONE, IDLE.target("easytier", Link.BLOCKED));
        assertEquals(Target.NONE, IDLE.target("easytier", null));
    }

    @Test public void natPierceAndUnknownModesNeverParticipate() {
        for (String mode : new String[]{"natpierce", "smart", "", "unknown", null}) {
            assertFalse(SmartRoutePolicy.supported(mode));
            for (Link link : Link.values()) assertEquals(Target.NONE, IDLE.target(mode, link));
        }
        assertTrue(SmartRoutePolicy.supported("lan"));
        assertTrue(SmartRoutePolicy.supported("easytier"));
    }

    @Test public void excludeBothEndsOfASavedNatPierceRouteEvenWhenThePortChanges() {
        String lan = "https://192.168.1.4:9443";
        String vpn = "https://10.0.2.4:9443";
        assertTrue(SmartRoutePolicy.distinctHosts(lan, vpn, ""));
        assertTrue(SmartRoutePolicy.distinctHosts(vpn, lan, "https://10.2.3.4:9443"));
        assertFalse(SmartRoutePolicy.distinctHosts(lan, vpn, "https://10.0.2.4:443"));
        assertFalse(SmartRoutePolicy.distinctHosts(vpn, lan, "10.0.2.4:443"));
        assertFalse(SmartRoutePolicy.distinctHosts(lan, "https://192.168.1.4:443", ""));
        assertFalse(SmartRoutePolicy.distinctHosts(lan, "not a URL", ""));
        assertFalse(SmartRoutePolicy.distinctHosts(null, vpn, ""));
    }

    @Test public void saveRejectsStaleResultsAndOnlyAllowsTheTwoOppositeDirections() {
        assertTrue(SmartRoutePolicy.canSwitch("lan", "lan", "easytier"));
        assertTrue(SmartRoutePolicy.canSwitch("easytier", "easytier", "lan"));
        for (String mode : new String[]{"lan", "easytier"}) {
            assertFalse(SmartRoutePolicy.canSwitch(mode, mode, mode));
            assertFalse(SmartRoutePolicy.canSwitch(mode, mode, "natpierce"));
            assertFalse(SmartRoutePolicy.canSwitch("natpierce", "natpierce", mode));
            assertFalse(SmartRoutePolicy.canSwitch(mode, "natpierce", "lan"));
        }
        assertFalse(SmartRoutePolicy.canSwitch("lan", "easytier", "easytier"));
        assertFalse(SmartRoutePolicy.canSwitch("easytier", "lan", "lan"));
        assertFalse(SmartRoutePolicy.canSwitch(null, null, "lan"));
    }

    @Test public void manualLockBackgroundPauseSendingPairingOrTransferEachVetoBothDirections() {
        for (Session blocked : new Session[]{
            new Session(false, true, false, false, false, false),
            new Session(true, false, false, false, false, false),
            new Session(true, true, true, false, false, false),
            new Session(true, true, false, true, false, false),
            new Session(true, true, false, false, true, false),
            new Session(true, true, false, false, false, true)
        }) {
            assertEquals(Target.NONE, blocked.target("lan", Link.TRANSPORT_LOST));
            assertEquals(Target.NONE, blocked.target("easytier", Link.HEALTHY));
            assertEquals(Target.NONE, blocked.target("easytier", Link.TRANSPORT_LOST));
        }
    }

    @Test public void noRouteOnAnotherVpnNatPierceMissingPermissionOrUnavailableNetwork() {
        for (Target target : new Target[]{Target.LAN, Target.EASYTIER}) {
            assertFalse(SmartRoutePolicy.networkAllowed(target, true, true, false, true, true));
            assertFalse(SmartRoutePolicy.networkAllowed(target, true, true, true, false, true));
            assertFalse(SmartRoutePolicy.networkAllowed(target, true, true, false, false, false));
            assertFalse(SmartRoutePolicy.networkAllowed(target, false, true, false, false, true));
            assertTrue(SmartRoutePolicy.networkAllowed(target, true, true, false, false, true));
        }
        assertFalse(SmartRoutePolicy.networkAllowed(Target.NONE, true, true, false, false, true));
        assertFalse(SmartRoutePolicy.networkAllowed(Target.LAN, true, false, false, false, true));
        assertTrue(SmartRoutePolicy.networkAllowed(Target.EASYTIER, true, false, false, false, true));
    }

    @Test public void debounceRequiresContinuousEvidenceOnOnePhysicalNetwork() {
        SmartRoutePolicy policy = new SmartRoutePolicy();
        assertFalse(policy.ready(Target.LAN, 11, 0));
        assertFalse(policy.ready(Target.LAN, 11, 3999));
        assertFalse(policy.ready(Target.LAN, 12, 4000));
        assertFalse(policy.ready(Target.LAN, 12, 7999));
        assertTrue(policy.ready(Target.LAN, 12, 8000));
        assertFalse(policy.ready(Target.EASYTIER, 12, 8001));
        assertFalse(policy.ready(Target.EASYTIER, 12, 10000));
        assertTrue(policy.ready(Target.EASYTIER, 12, 10001));
    }

    @Test public void interruptedEvidenceCannotSurviveManualSelectionOrNetworkLoss() {
        SmartRoutePolicy policy = new SmartRoutePolicy();
        assertFalse(policy.ready(Target.EASYTIER, 11, 0));
        assertFalse(policy.ready(Target.NONE, 11, 2000));
        assertFalse(policy.ready(Target.EASYTIER, 11, 2001));
        assertFalse(policy.ready(Target.EASYTIER, 0, 4001));
        assertFalse(policy.ready(Target.EASYTIER, 11, 4002));
        policy.reset();
        assertFalse(policy.ready(Target.EASYTIER, 11, 6002));
        assertTrue(policy.ready(Target.EASYTIER, 11, 8002));
    }

    @Test public void switchHoldSurvivesStopAndNetworkChangesAndRequiresFreshConfirmation() {
        SmartRoutePolicy policy = new SmartRoutePolicy();
        policy.switched(100);
        policy.reset();
        assertFalse(policy.ready(Target.LAN, 11, 101));
        assertFalse(policy.ready(Target.LAN, 12, 30099));
        assertFalse(policy.ready(Target.LAN, 12, 30100));
        assertFalse(policy.ready(Target.LAN, 12, 34099));
        assertTrue(policy.ready(Target.LAN, 12, 34100));
    }

    @Test public void failedProbesBackOffPerNetworkAndSuccessfulSwitchClearsFailures() {
        SmartRoutePolicy policy = new SmartRoutePolicy();
        long now = 0;
        for (long delay : new long[]{30000, 60000, 120000, 120000}) {
            policy.failed(7, now);
            now += delay;
            assertFalse(policy.ready(Target.LAN, 7, now - 1));
            assertFalse(policy.ready(Target.LAN, 7, now));
            now += 4000;
            assertTrue(policy.ready(Target.LAN, 7, now));
        }
        policy.failed(7, now);
        assertFalse(policy.ready(Target.LAN, 8, now));
        assertTrue(policy.ready(Target.LAN, 8, now + 4000));
        policy.switched(now + 4000);
        assertFalse(policy.ready(Target.EASYTIER, 7, now + 34000));
        assertTrue(policy.ready(Target.EASYTIER, 7, now + 36000));
    }
}
