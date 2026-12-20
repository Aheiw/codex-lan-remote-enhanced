package dev.codexlan.remote;

import static org.junit.Assert.*;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class SubmissionSyncTest {
    @Test public void onlyLiveMatchingModelConfirmsBeforeAcknowledgement() throws Exception {
        JSONObject request = new JSONObject().put("threadId","a").put("model","m").put("effort","high");
        JSONObject thread = new JSONObject().put("id","a").put("model","m").put("reasoningEffort","high");
        assertFalse(ModelPresentation.appliedToThread(request, thread));
        assertTrue(ModelPresentation.appliedToThread(request, thread.put("ready", true)));
        assertFalse(ModelPresentation.appliedToThread(request, thread.put("metadataOnly", true)));
        assertFalse(ModelPresentation.appliedToThread(request, thread.put("metadataOnly", false).put("historyPending", true)));
        assertFalse(ModelPresentation.appliedToThread(request, thread.put("historyPending", false).put("id","b")));
        assertFalse(ModelPresentation.appliedToThread(request, thread.put("id","a").put("reasoningEffort","low")));
        assertFalse(ModelPresentation.appliedToThread(request, thread.put("reasoningEffort","high").put("model","other")));
    }

    @Test public void readbackMustMatchRequestedTier() throws Exception {
        JSONObject request = new JSONObject().put("model","m").put("effort","high").put("serviceTier","priority");
        JSONObject settings = new JSONObject().put("model","m").put("effort","high");
        assertFalse(ModelPresentation.applied(request, settings, "effort"));
        assertFalse(ModelPresentation.applied(request, settings.put("serviceTier","default"), "effort"));
        assertTrue(ModelPresentation.applied(request, settings.put("serviceTier","priority"), "effort"));
    }

    @Test public void creationSkipsSecondSelectOnlyForFullSelectedSnapshot() throws Exception {
        JSONObject first = new JSONObject().put("id","a");
        JSONObject state = new JSONObject().put("threads", new JSONArray().put(first).put(new JSONObject().put("id","b")));
        assertFalse(MobileState.selectedSnapshot(new JSONObject(), "a"));
        assertFalse(MobileState.selectedSnapshot(state, "b"));
        assertTrue(MobileState.selectedSnapshot(state, "a"));
        first.put("metadataOnly", true);
        assertFalse(MobileState.selectedSnapshot(state, "a"));
    }
}
