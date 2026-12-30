package dev.codexlan.remote;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class DownloadRecordTest {
    private static final class DialogTick implements ChatFiles.DownloadDialogs.Tick {
        int updates, stops;
        boolean pending;

        @Override public void run() {
            assertFalse("timer already scheduled", pending);
            pending = true;
            updates++;
        }

        @Override public void stop() {
            pending = false;
            stops++;
        }
    }

    @Test public void sharedDownloadRefreshesVisibleDialogsOnceAndCancelsOldTimersFirst() {
        var dialogs = new ChatFiles.DownloadDialogs();
        var first = new DialogTick();
        var second = new DialogTick();
        dialogs.show(first);
        dialogs.show(first);
        dialogs.show(second);
        assertEquals(1, first.updates);
        assertEquals(1, second.updates);
        dialogs.refresh();
        assertEquals(2, first.updates);
        assertEquals(2, second.updates);
        dialogs.dismiss(first);
        dialogs.dismiss(first);
        dialogs.refresh();
        assertFalse(first.pending);
        assertEquals(2, first.stops);
        assertEquals(2, first.updates);
        assertTrue(second.pending);
        assertEquals(3, second.updates);
    }

    @Test public void closingTransferStopsTimersAndIgnoresLateShowAndRefresh() {
        var dialogs = new ChatFiles.DownloadDialogs();
        var tick = new DialogTick();
        dialogs.show(tick);
        dialogs.close();
        dialogs.close();
        dialogs.refresh();
        dialogs.dismiss(tick);
        dialogs.show(tick);
        dialogs.refresh();
        assertFalse(tick.pending);
        assertEquals(1, tick.updates);
        assertEquals(1, tick.stops);
    }

    @Test public void downloadDialogSkipsIdenticalTicksButRefreshesPauseAndRetry() {
        var formatted = new java.util.ArrayList<Long>();
        var display = new ChatFiles.DownloadDisplay(bytes -> {
            formatted.add(bytes);
            return bytes + " B";
        });
        assertTrue(display.update(10, 100, "下载中", false));
        assertEquals(100, display.progress);
        assertEquals("10%", display.percent);
        assertEquals("10 B / 100 B\n下载中", display.detail);
        for (int i = 0; i < 50; i++) assertFalse(display.update(10, 100, new String("下载中"), false));
        assertTrue(display.update(10, 100, "下载中", true));
        assertTrue(display.update(10, 100, "已暂停", true));
        assertFalse(display.update(10, 100, "已暂停", true));
        assertTrue(display.update(10, 100, "等待网络恢复 · 重试 1", false));
        assertEquals("10 B / 100 B\n等待网络恢复 · 重试 1", display.detail);
        assertEquals(2, formatted.size());
        assertTrue(display.update(25, 100, "下载中", false));
        assertEquals("25 B / 100 B\n下载中", display.detail);
        assertEquals(3, formatted.size());
    }

    @Test public void changingFolderEntriesClearsStalePercentAndRebindsZeroBytes() {
        var display = new ChatFiles.DownloadDisplay(bytes -> bytes + " B");
        assertTrue(display.update(0, -1, "准备", false));
        assertEquals("准备", display.detail);
        assertTrue(display.update(0, 64, "开始", false));
        assertEquals("0%", display.percent);
        assertEquals("0 B / 64 B\n开始", display.detail);
        assertTrue(display.update(64, 64, "完成", false));
        assertEquals("100%", display.percent);
        assertTrue(display.update(0, 0, "下一项", false));
        assertEquals("", display.percent);
        assertEquals(0, display.progress);
        assertEquals("下一项", display.detail);
        assertTrue(display.update(0, 32, "开始", false));
        assertEquals("0 B / 32 B\n开始", display.detail);
        assertTrue(display.update(8, -1, "读取中", false));
        assertEquals("已下载 8 B", display.detail);
        assertTrue(display.update(8, 16, "读取中", false));
        assertEquals("50%", display.percent);
        assertEquals("8 B / 16 B\n读取中", display.detail);
        assertTrue(display.update(8, 32, "读取中", false));
        assertEquals("25%", display.percent);
    }

    @Test public void progressBarAndBytesAdvanceWithinTheSameDisplayedPercent() {
        var display = new ChatFiles.DownloadDisplay(bytes -> bytes + " B");
        assertTrue(display.update(130, 1000, "下载中", false));
        assertEquals("13%", display.percent);
        String percent = display.percent;
        assertTrue(display.update(139, 1000, "下载中", false));
        assertSame(percent, display.percent);
        assertEquals(139, display.progress);
        assertEquals("139 B / 1000 B\n下载中", display.detail);
        assertTrue(display.update(140, 1000, "下载中", false));
        assertEquals("14%", display.percent);
        assertTrue(display.update(0, 0, "下一项", false));
        assertEquals("", display.percent);
        assertTrue(display.update(1, 1000, "下载中", false));
        assertEquals("0%", display.percent);
    }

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
