package dev.codexlan.remote;

import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertEquals;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class ModelPresentationTest {
    @Test public void popupRefreshesOnProviderChangesEvenWhenCurrentSettingsStayTheSame() throws Exception {
        JSONArray current = new JSONArray().put(new JSONObject().put("model", "one").put("displayName", "First"));
        JSONArray updated = new JSONArray(current.toString());
        assertEquals(true, ModelPresentation.sameCatalog(current, updated));
        updated.getJSONObject(0).put("displayName", "Renamed");
        assertEquals(false, ModelPresentation.sameCatalog(current, updated));
        updated = new JSONArray(current.toString()).put(new JSONObject().put("model", "two"));
        assertEquals(false, ModelPresentation.sameCatalog(current, updated));
        assertEquals(false, ModelPresentation.sameCatalog(updated, current));
    }

    @Test public void currentModelMatchesByIdInsteadOfFallingBackToTheFirstRow() throws Exception {
        JSONObject first = new JSONObject().put("model", "gemini-auto");
        JSONObject current = new JSONObject().put("model", "astra-apifuili");
        JSONObject listedCurrent = new JSONObject().put("model", "astra-apifuili");
        JSONArray models = new JSONArray().put(first).put(listedCurrent);

        assertSame(listedCurrent, ModelPresentation.currentModel(models, current));
    }

    @Test public void missingCurrentModelIsNotMisrepresentedAsTheFirstAvailableModel() throws Exception {
        JSONArray models = new JSONArray().put(new JSONObject().put("model", "gemini-auto"));

        assertNull(ModelPresentation.currentModel(models, new JSONObject().put("model", "astra-apifuili")));
    }

    @Test public void emptyCurrentModelUsesTheDesktopDefault() throws Exception {
        JSONObject first = new JSONObject().put("model", "gemini-auto");

        assertSame(first, ModelPresentation.currentModel(new JSONArray().put(first), new JSONObject()));
    }

    @Test public void popupUsesTheSameCurrentModelAndEffortAsTheChatLabel() throws Exception {
        JSONObject catalogCurrent = new JSONObject()
            .put("model", "gemini-auto").put("effort", "low").put("serviceTier", "default");
        JSONObject thread = new JSONObject()
            .put("model", "astra-apifuili").put("reasoningEffort", "persistent").put("serviceTier", "priority");

        JSONObject current = ModelPresentation.currentSettings(catalogCurrent, thread);
        assertEquals("astra-apifuili", current.getString("model"));
        assertEquals("persistent", current.getString("effort"));
        assertEquals("priority", current.getString("serviceTier"));
        assertEquals("gemini-auto", catalogCurrent.getString("model"));
    }

    @Test public void openPopupSettingsDetectExternalModelOrEffortChanges() throws Exception {
        JSONObject shown = new JSONObject()
            .put("model", "gemini-auto").put("effort", "low").put("serviceTier", "default");
        JSONObject unchanged = new JSONObject()
            .put("model", "gemini-auto").put("effort", "low").put("serviceTier", "default");
        JSONObject changed = new JSONObject()
            .put("model", "astra-apifuili").put("effort", "persistent").put("serviceTier", "priority");

        assertEquals(true, ModelPresentation.sameSettings(shown, unchanged));
        assertEquals(false, ModelPresentation.sameSettings(shown, changed));
    }
}
