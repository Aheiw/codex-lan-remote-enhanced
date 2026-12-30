package dev.codexlan.remote;

import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipInputStream;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class FolderTransferTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    @Test public void rejectsInvalidFileIdsBeforeLookingUpCachedEntries() throws Exception {
        File target = folder.newFile("invalid.zip");
        File cache = folder.newFolder("invalid.zip.entries");
        for (String id : new String[] { "a".repeat(63), "0".repeat(65), "A".repeat(64), "g".repeat(64) }) {
            Files.write(cache.toPath().resolve(id), new byte[] { 1 });
            JSONArray selection = new JSONArray().put(new JSONObject().put("id", id).put("name", "file"));
            IOException error = assertThrows(IOException.class, () ->
                FolderTransfer.fetch(null, "chat", selection, target, () -> false, (bytes, total) -> fail()));
            assertEquals("电脑文件编号无效", error.getMessage());
        }
    }

    @Test public void resumedArchiveCopiesOnlyCurrentEntryBytesInSelectionOrder() throws Exception {
        File target = folder.newFile("selection.zip");
        File cache = folder.newFolder("selection.zip.entries");
        JSONArray selection = new JSONArray();
        byte[][] contents = { new byte[65537], new byte[0], new byte[7], new byte[65536] };
        Random random = new Random(78);
        for (int i = 0; i < contents.length; i++) {
            random.nextBytes(contents[i]);
            String id = Integer.toHexString(9 + i).repeat(64);
            Files.write(cache.toPath().resolve(id), contents[i]);
            selection.put(new JSONObject().put("id", id).put("name", "文件" + i));
        }
        RemoteApi.DownloadProgress cached = (bytes, total) -> fail("Cached files must not be downloaded again");
        AtomicInteger checks = new AtomicInteger();
        assertThrows(InterruptedIOException.class, () ->
            FolderTransfer.fetch(null, "chat", selection, target, () -> checks.incrementAndGet() == 3, cached));

        FolderTransfer.fetch(null, "chat", selection, target, () -> false, cached);
        try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(target.toPath()))) {
            for (int i = 0; i < contents.length; i++) {
                assertEquals("文件" + i, zip.getNextEntry().getName());
                assertArrayEquals(contents[i], zip.readAllBytes());
            }
            assertNull(zip.getNextEntry());
        }
    }
}
