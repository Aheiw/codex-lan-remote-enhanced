package dev.codexlan.remote;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class DownloadRecordTest {
    @Test public void retryUsesOriginalComputerAndChatWithoutPersistingSession() throws Exception {
        JSONObject original = new JSONObject().put("id", "abc").put("name", "note.htm")
            .put("kind", "text").put("computer", true).put("token", "private").put("paused", true);
        JSONObject row = new JSONObject(DownloadRecord.source("pc", "thread", original).toString());
        assertTrue(DownloadRecord.matches(row, "pc"));
        assertFalse(DownloadRecord.matches(row, "other"));
        assertFalse(DownloadRecord.matches(row, null));
        assertEquals("thread", row.getString("chat"));
        assertEquals("abc", row.getString("id"));
        assertTrue(row.getBoolean("computer"));
        assertFalse(row.has("paused"));
        assertFalse(row.has("token"));
        row.remove("chat");
        assertFalse(DownloadRecord.matches(row, "pc"));
    }

    @Test public void selectionKeepsOnlyFieldsNeededToBuildZip() throws Exception {
        JSONArray files = new JSONArray()
            .put(new JSONObject().put("id","a").put("name","folder").put("directory",true).put("path","private"))
            .put(new JSONObject().put("id","b").put("name","note.md").put("contents","private"));
        JSONObject row = DownloadRecord.source("pc", "chat", new JSONObject().put("id","zip-a").put("selection",files));
        assertFalse(row.toString().contains("private"));
        JSONArray selection = row.getJSONArray("selection");
        assertEquals(2, selection.length());
        assertTrue(selection.getJSONObject(0).getBoolean("directory"));
        assertFalse(selection.getJSONObject(1).getBoolean("directory"));
        assertEquals("note.md", selection.getJSONObject(1).getString("name"));
        assertEquals("b", selection.getJSONObject(1).getString("id"));
    }
}
