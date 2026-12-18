package dev.codexlan.remote;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ConnectionModeSelectionTest {
    @Test public void savedModeRestoresEachOfTheThreeRoutes() {
        assertEquals(ConnectionModeSelection.LAN, ConnectionModeSelection.savedMode("lan"));
        assertEquals(ConnectionModeSelection.EASYTIER, ConnectionModeSelection.savedMode("easytier"));
        assertEquals(ConnectionModeSelection.NATPIERCE, ConnectionModeSelection.savedMode("natpierce"));
        assertEquals(ConnectionModeSelection.LAN, ConnectionModeSelection.savedMode("unknown"));
    }

    @Test public void radioSelectionMapsEachRouteWithoutFallingThroughToAnotherTunnel() {
        assertEquals("lan", ConnectionModeSelection.selectedMode(10, 10, 20, 30));
        assertEquals("easytier", ConnectionModeSelection.selectedMode(20, 10, 20, 30));
        assertEquals("natpierce", ConnectionModeSelection.selectedMode(30, 10, 20, 30));
    }

    @Test public void natPierceUsesItsOwnSetupInsteadOfAnIpAddressOrEasyTierForm() {
        assertFalse(ConnectionModeSelection.needsAddress(ConnectionModeSelection.NATPIERCE));
        assertFalse(ConnectionModeSelection.usesEasyTierSettings(ConnectionModeSelection.NATPIERCE));
        assertTrue(ConnectionModeSelection.usesNatPierceSettings(ConnectionModeSelection.NATPIERCE));
    }

    @Test public void lanAndEasyTierKeepTheirAddressAndOnlyEasyTierShowsItsOwnSettings() {
        assertTrue(ConnectionModeSelection.needsAddress(ConnectionModeSelection.LAN));
        assertTrue(ConnectionModeSelection.needsAddress(ConnectionModeSelection.EASYTIER));
        assertFalse(ConnectionModeSelection.usesEasyTierSettings(ConnectionModeSelection.LAN));
        assertTrue(ConnectionModeSelection.usesEasyTierSettings(ConnectionModeSelection.EASYTIER));
        assertFalse(ConnectionModeSelection.usesNatPierceSettings(ConnectionModeSelection.EASYTIER));
    }
}
