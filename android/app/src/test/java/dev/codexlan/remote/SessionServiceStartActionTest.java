package dev.codexlan.remote;

import org.junit.Test;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class SessionServiceStartActionTest {
    @Test public void reloadsSavedConnectionOnlyForRouteActions() {
        assertTrue(SessionService.reloadSavedConnectionForAction("refresh"));
        assertTrue(SessionService.reloadSavedConnectionForAction("switch-address"));
        assertTrue(SessionService.reloadSavedConnectionForAction(SessionService.ACTION_RESUME_NETWORK));
        assertFalse(SessionService.reloadSavedConnectionForAction(null));
        assertFalse(SessionService.reloadSavedConnectionForAction(SessionService.ACTION_THREAD_CREATED));
        assertFalse(SessionService.reloadSavedConnectionForAction("refresh-usage"));
        assertFalse(SessionService.reloadSavedConnectionForAction(SessionService.ACTION_REFRESH_CATALOG));
        assertFalse(SessionService.reloadSavedConnectionForAction("approval"));
    }
}
