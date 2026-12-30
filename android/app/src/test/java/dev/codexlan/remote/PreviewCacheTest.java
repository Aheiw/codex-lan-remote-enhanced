package dev.codexlan.remote;

import android.app.Activity;
import android.content.SharedPreferences;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class PreviewCacheTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();
    private ChatFiles cache;
    private Activity activity;
    private String pendingSave = "";
    private String pendingPicker;
    private Runnable afterFileRead;
    private boolean finishing;

    @Before public void setUp() {
        SharedPreferences prefs = (SharedPreferences) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[]{SharedPreferences.class, SharedPreferences.Editor.class}, (proxy, method, args) -> switch (method.getName()) {
                case "getString" -> switch ((String) args[0]) {
                    case "file" -> {
                        String snapshot = pendingSave;
                        if (afterFileRead != null) afterFileRead.run();
                        yield snapshot;
                    }
                    case "picker" -> pendingPicker == null ? args[1] : pendingPicker;
                    default -> args[1];
                };
                case "getBoolean", "getLong" -> args[1];
                case "contains" -> false;
                case "edit" -> proxy;
                case "putString", "remove" -> {
                    String value = args.length == 1 ? null : (String) args[1];
                    switch ((String) args[0]) {
                        case "file" -> pendingSave = value == null ? "" : value;
                        case "picker" -> pendingPicker = value;
                        default -> throw new AssertionError(args[0]);
                    }
                    yield proxy;
                }
                case "apply" -> null;
                default -> throw new AssertionError(method);
            });
        activity = new Activity() {
            @Override public File getCacheDir() { return folder.getRoot(); }
            @Override public SharedPreferences getSharedPreferences(String name, int mode) { return prefs; }
            @Override public boolean isFinishing() { return finishing; }
        };
        cache = new ChatFiles(new UiKit(activity, new UiPalette(activity)));
    }

    @After public void tearDown() {
        finishing = true;
        cache.close();
    }

    private static String read(File file) throws Exception {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    private static File write(File file, String text) throws IOException {
        return Files.write(file.toPath(), text.getBytes(StandardCharsets.UTF_8)).toFile();
    }

    private void trim(File[] files, File current) {
        var byName = new java.util.LinkedHashMap<String, File>();
        for (File file : files) byName.put(file.getName(), file);
        cache.trimCacheFiles(byName.keySet().toArray(new String[0]), current, byName::get);
    }

    private static final class CountingFile extends File {
        final long modified;
        final long size;
        int modifiedCalls;
        int lengthCalls;
        int deleteCalls;
        boolean deleted;
        boolean vanished;

        CountingFile(String name, long modified, long size) {
            super(name);
            this.modified = modified;
            this.size = size;
        }

        @Override public long lastModified() {
            modifiedCalls++;
            return modified;
        }

        @Override public long length() {
            lengthCalls++;
            return vanished ? 0 : size;
        }

        @Override public boolean delete() {
            deleteCalls++;
            deleted = true;
            return false;
        }
    }

    @Test public void readsAttributesOnceAndKeepsEqualTimestampOrderStable() {
        CountingFile[] files = new CountingFile[49];
        for (int i = 0; i < files.length; i++)
            files[i] = new CountingFile("cache-" + i, 7, 1);

        trim(files, null);

        for (int i = 0; i < 48; i++) assertFalse(files[i].deleted);
        assertTrue(files[48].deleted);
        for (CountingFile file : files) {
            assertEquals(1, file.modifiedCalls);
            assertEquals(1, file.lengthCalls);
            assertEquals(file.deleted ? 1 : 0, file.deleteCalls);
        }
    }

    @Test public void preservesCurrentFileAtCountAndSizeBoundaries() {
        CountingFile[] atSizeLimit = new CountingFile[48];
        for (int i = 0; i < atSizeLimit.length; i++)
            atSizeLimit[i] = new CountingFile("size-" + i, 100 - i, 2L * 1024 * 1024);
        trim(atSizeLimit, atSizeLimit[47]);
        for (CountingFile file : atSizeLimit) {
            assertFalse(file.deleted);
            assertEquals(1, file.lengthCalls);
            assertEquals(0, file.modifiedCalls);
        }

        CountingFile[] atCountLimit = new CountingFile[49];
        for (int i = 0; i < atCountLimit.length; i++)
            atCountLimit[i] = new CountingFile("count-" + i, 100 - i, 1);
        trim(atCountLimit, atCountLimit[48]);
        for (CountingFile file : atCountLimit) assertFalse(file.deleted);
    }

    @Test public void sortsSmallDirectoriesOnlyWhenTheyExceedTheByteBudget() {
        CountingFile oldest = new CountingFile("old", 1, 1);
        CountingFile current = new CountingFile("current", 2, 1);
        CountingFile newest = new CountingFile("new", 3, 96L * 1024 * 1024);
        CountingFile[] files = {oldest, current, newest};

        trim(files, current);

        assertTrue(oldest.deleted);
        assertFalse(current.deleted);
        assertFalse(newest.deleted);
        for (CountingFile file : files) {
            assertEquals(1, file.lengthCalls);
            assertEquals(1, file.modifiedCalls);
        }
    }

    @Test public void reusesGeneratedFileAttributesUntilEvictionAndRereadsOtherPaths() throws Exception {
        File exported = cache.writeExport("cached.md", "content");
        CountingFile cached = new CountingFile(exported.getPath(), 0, 0);
        CountingFile older = new CountingFile("old", 1, 96L * 1024 * 1024);
        CountingFile newer = new CountingFile("new", Long.MAX_VALUE, 96L * 1024 * 1024);

        cache.trimCacheFiles(new String[]{exported.getName(), older.getName()}, null, name -> {
            assertEquals(older.getName(), name);
            return older;
        });
        assertTrue(older.deleted);
        assertTrue(exported.isFile());
        trim(new File[]{exported, newer}, null);
        assertFalse(exported.exists());

        trim(new File[]{cached, older}, null);
        assertEquals(1, cached.lengthCalls);
        assertEquals(2, older.lengthCalls);
    }

    @Test public void repeatedExportsTrimOldFilesAndKeepThePendingSave() throws Exception {
        File root = folder.newFolder("previews");
        File pending = Files.write(root.toPath().resolve("pending.md"), "save".getBytes(StandardCharsets.UTF_8)).toFile();
        assertTrue(pending.setLastModified(1000));
        File temporary = Files.write(root.toPath().resolve("incoming.tmp"), "partial".getBytes(StandardCharsets.UTF_8)).toFile();
        pendingSave = pending.getName();
        for (int i = 0; i < 96; i++) {
            File exported = cache.writeExport("聊天.md", "内容 " + i);
            assertEquals("内容 " + i, read(exported));
        }
        assertEquals(48 + 2, root.listFiles().length);
        assertEquals("save", read(pending));
        assertEquals("partial", read(temporary));

        pendingSave = "";
        cache.writeExport("next.md", "next");
        assertFalse(pending.exists());
        assertEquals(48 + 1, root.listFiles().length);
    }

    @Test public void concurrentExportsPublishWholeFilesAndLeaveNoTemporaryCopies() throws Exception {
        File root = folder.newFolder("previews");
        for (int i = 0; i < 48; i++) {
            File old = Files.createFile(root.toPath().resolve("old-" + i)).toFile();
            assertTrue(old.setLastModified(1000L + i * 1000L));
        }
        var pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            var first = pool.submit(() -> {
                start.await();
                return cache.writeExport("same.md", "first");
            });
            var second = pool.submit(() -> {
                start.await();
                return cache.writeExport("same.md", "second");
            });
            start.countDown();
            assertEquals("first", read(first.get(10, TimeUnit.SECONDS)));
            assertEquals("second", read(second.get(10, TimeUnit.SECONDS)));
            assertEquals(48, root.listFiles().length);
            assertFalse(new File(root, "old-0").exists());
            assertFalse(new File(root, "old-1").exists());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test public void distinguishesCompletedTmpAttachmentsFromPartialWritesAndClearsMetadata() throws Exception {
        File root = folder.newFolder("previews");
        File temporary = write(new File(root, "preview-123.tmp"), "partial");
        File draft = write(folder.newFile("draft.bin"), "draft");
        File nested = folder.newFolder("previews", "other");
        for (int i = 0; i < 64; i++) cache.writeExport("report.tmp", "content " + i);
        File last = cache.writeExport("pending.tmp", "save");
        assertEquals(48, root.listFiles(File::isFile).length - 1);
        pendingSave = last.getName();

        assertEquals(47, cache.clearPreviewCache());
        assertEquals("save", read(last));
        assertTrue(cache.saveResult(208, Activity.RESULT_CANCELED, null));
        assertEquals(1, cache.clearPreviewCache());
        assertEquals(0, cache.clearPreviewCache());
        assertEquals("partial", read(temporary));
        assertEquals("draft", read(draft));
        assertTrue(nested.isDirectory());
        CountingFile recreated = new CountingFile(last.getPath(), 1, 0);
        trim(new File[]{recreated}, null);
        assertEquals(1, recreated.lengthCalls);
    }

    @Test public void protectsPickedBytesUntilAllCopiesFinishAcrossActivities() throws Exception {
        File root = folder.newFolder("previews");
        File picked = write(new File(root, ChatFiles.previewName("download", "file.txt")), "original");
        assertTrue(picked.setLastModified(1000));
        pendingSave = picked.getName();
        ChatFiles other = new ChatFiles(new UiKit(activity, new UiPalette(activity)));
        try (ChatFiles.PreviewSave first = cache.finishPicker(true)) {
            assertEquals("", pendingSave);
            pendingSave = picked.getName();
            try (ChatFiles.PreviewSave second = other.finishPicker(true)) {
                for (int i = 0; i < 48; i++) other.writeExport("note.md", "note " + i);
                File download = write(folder.newFile("incoming.part"), "updated");
                File updated = other.publishPreview(download, picked, -1);
                assertNotEquals(picked, updated);
                assertTrue(updated.getName().endsWith("-file.txt"));
                assertEquals("updated", read(updated));
                assertEquals(48, other.clearPreviewCache());
                assertEquals("original", read(picked));
            }
            assertEquals(0, other.clearPreviewCache());
            try (InputStream input = first.open(root)) {
                assertEquals('o', input.read());
            }
        } finally {
            other.close();
        }
        assertEquals(1, cache.clearPreviewCache());
        assertFalse(picked.exists());
    }

    @Test public void failedCopyReleasesProtectionAndRejectsPathsOutsidePreviews() throws Exception {
        File root = folder.newFolder("previews");
        File outside = write(folder.newFile("outside.txt"), "private");
        pendingSave = "../outside.txt";
        try (ChatFiles.PreviewSave save = cache.finishPicker(true)) {
            assertThrows(IOException.class, () -> save.open(root));
        }
        pendingSave = "missing.txt";
        try (ChatFiles.PreviewSave save = cache.finishPicker(true)) {
            assertThrows(IOException.class, () -> save.open(root));
        }
        write(new File(root, "missing.txt"), "new");
        assertEquals(1, cache.clearPreviewCache());
        assertEquals("private", read(outside));
    }

    @Test public void unrelatedResultCannotConsumeAnotherWindowsSource() throws Exception {
        File selected = cache.writeExport("计划.md", "另一个窗口的内容");
        pendingSave = selected.getName();
        pendingPicker = "another-window";
        try (ChatFiles.PreviewSave unexpected = cache.finishPicker(true)) {
            assertNull(unexpected);
        }
        assertTrue(cache.saveResult(208, Activity.RESULT_CANCELED, null));
        assertEquals(selected.getName(), pendingSave);
        assertEquals(0, cache.clearPreviewCache());
        assertEquals("另一个窗口的内容", read(selected));
    }

    @Test public void protectsGeneratedFileUntilUiHandoffAndReleasesAfterClose() throws Exception {
        String body = "在界面回调前清理";
        Runnable show = cache.prepareGeneratedSave("计划.md", body.getBytes(StandardCharsets.UTF_8), "text/markdown");
        File root = new File(folder.getRoot(), "previews");
        File[] files = root.listFiles();
        assertNotNull(files);
        assertEquals(1, files.length);
        File pending = files[0];
        assertTrue(pending.setLastModified(1000));
        assertEquals(0, cache.clearPreviewCache());
        for (int i = 0; i < 48; i++) cache.writeExport("chat.md", "export " + i);
        assertEquals(48, cache.clearPreviewCache());
        assertEquals(body, read(pending));
        cache.close();
        show.run();
        assertNull(pendingPicker);
        assertEquals(1, cache.clearPreviewCache());
    }

    @Test public void clearCannotMissTheHandoffFromGeneratedFileToPicker() throws Exception {
        File plan = cache.writeExport("计划.md", "交接时清理");
        ChatFiles.PreviewSave pending = new ChatFiles.PreviewSave(plan.getName());
        // Simulate the UI taking ownership immediately after cleanup reads the old preference.
        afterFileRead = () -> {
            afterFileRead = null;
            assertTrue(cache.beginPicker(plan.getName()));
            pending.close();
        };
        int removed = cache.clearPreviewCache();
        if (afterFileRead != null) afterFileRead.run();
        assertEquals(0, removed);
        assertEquals(0, cache.clearPreviewCache());
        assertEquals("交接时清理", read(plan));
        assertNull(cache.finishPicker(false));
        assertEquals(1, cache.clearPreviewCache());
    }

    @Test public void restoresOnlyTheMatchingPickerAndCopiesOriginalPlanBytes() throws Exception {
        String markdown = "# 计划\r\n\r\n- 先写测试 🧪\n".repeat(4096);
        File plan = cache.writeExport("计划.md", markdown);
        assertTrue(plan.getName().endsWith("-计划.md"));
        assertTrue(cache.beginPicker(plan.getName()));
        String id = cache.pickerId();
        assertNotNull(id);
        assertEquals(pendingPicker, id);
        cache.close();
        assertNull(cache.finishPicker(true));
        cache = new ChatFiles(new UiKit(activity, new UiPalette(activity)));
        cache.restorePicker("stale");
        assertNull(cache.pickerId());
        assertNull(cache.finishPicker(true));
        assertEquals(0, cache.clearPreviewCache());
        cache.restorePicker(id);
        assertEquals(id, cache.pickerId());
        assertFalse(cache.beginPicker("second.md"));
        try (ChatFiles.PreviewSave save = cache.finishPicker(true)) {
            assertNotNull(save);
            assertNull(cache.pickerId());
            assertEquals("", pendingSave);
            assertNull(pendingPicker);
            assertNull(cache.finishPicker(true));
            assertEquals(0, cache.clearPreviewCache());
            try (InputStream input = save.open(plan.getParentFile())) {
                assertArrayEquals(markdown.getBytes(StandardCharsets.UTF_8), input.readAllBytes());
            }
        }
        assertEquals(1, cache.clearPreviewCache());
    }

    @Test public void discardedTaskDoesNotBlockOrClaimANewSave() throws Exception {
        File old = cache.writeExport("计划.md", "old");
        assertTrue(cache.beginPicker(old.getName()));
        String oldId = cache.pickerId();
        cache.close();
        cache = new ChatFiles(new UiKit(activity, new UiPalette(activity)));
        File current = cache.writeExport("计划.md", "current");
        assertTrue(cache.beginPicker(current.getName()));
        ChatFiles restored = new ChatFiles(new UiKit(activity, new UiPalette(activity)));
        try {
            restored.restorePicker(oldId);
            assertNull(restored.finishPicker(true));
            assertEquals(current.getName(), pendingSave);
            assertEquals(1, restored.clearPreviewCache());
            assertEquals("current", read(current));
        } finally {
            restored.close();
        }
    }

    @Test public void guardsThePickerAcrossWindowsUntilCancellationOrFinish() throws Exception {
        File first = cache.writeExport("计划.md", "first");
        File second = cache.writeExport("计划.md", "second");
        ChatFiles other = new ChatFiles(new UiKit(activity, new UiPalette(activity)));
        try {
            assertTrue(cache.beginPicker(first.getName()));
            String oldId = cache.pickerId();
            assertFalse(other.beginPicker(second.getName()));
            assertFalse(other.saveResult(207, Activity.RESULT_CANCELED, null));
            assertTrue(other.saveResult(208, Activity.RESULT_CANCELED, null));
            assertEquals(first.getName(), pendingSave);
            assertTrue(cache.saveResult(208, Activity.RESULT_CANCELED, null));
            assertTrue(other.beginPicker(second.getName()));
            cache.restorePicker(oldId);
            assertNull(cache.finishPicker(true));
            assertEquals(1, cache.clearPreviewCache());
            assertEquals("second", read(second));
        } finally {
            finishing = true;
            other.close();
        }
        assertEquals("", pendingSave);
        assertNull(pendingPicker);
        assertEquals(1, cache.clearPreviewCache());
    }

    @Test public void publishesCompletedDownloadAfterSystemReclaimsPreviewDirectory() throws Exception {
        File old = cache.writeExport("old.md", "old");
        File root = old.getParentFile();
        File download = write(folder.newFile("incoming.part"), "new");
        Files.delete(old.toPath());
        Files.delete(root.toPath());
        File target = new File(root, ChatFiles.previewName("download", "file.txt"));
        assertEquals(target, cache.publishPreview(download, target, -1));
        assertEquals("new", read(target));
        assertFalse(download.exists());
        CountingFile recreated = new CountingFile(old.getPath(), 1, 0);
        trim(new File[]{recreated}, null);
        assertEquals(1, recreated.lengthCalls);
    }

    @Test public void clearingDuringPublicationKeepsPickerAndUnfinishedWrites() throws Exception {
        File root = folder.newFolder("previews");
        File picked = cache.writeExport("picked.md", "save");
        pendingSave = picked.getName();
        File temporary = write(new File(root, "preview-123.tmp"), "partial");
        File part = write(folder.newFile("download.part"), "download");
        File target = new File(root, ChatFiles.previewName("download", "result.tmp"));
        var pool = Executors.newFixedThreadPool(3);
        CountDownLatch start = new CountDownLatch(1);
        try {
            var download = pool.submit(() -> {
                start.await();
                return cache.publishPreview(part, target, -1);
            });
            var export = pool.submit(() -> {
                start.await();
                return cache.writeExport("chat.md", "export");
            });
            var clear = pool.submit(() -> {
                start.await();
                return cache.clearPreviewCache();
            });
            start.countDown();
            assertEquals(target, download.get(10, TimeUnit.SECONDS));
            File exported = export.get(10, TimeUnit.SECONDS);
            int removed = clear.get(10, TimeUnit.SECONDS);
            if (target.exists()) assertEquals("download", read(target));
            if (exported.exists()) assertEquals("export", read(exported));
            assertEquals(2, removed + cache.clearPreviewCache());
            assertEquals("save", read(picked));
            assertEquals("partial", read(temporary));
            assertEquals(2, root.listFiles().length);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test public void ignoresTmpFilesWhenScanningCacheDirectory() throws Exception {
        File root = folder.newFolder("previews");
        for (int i = 0; i < 48; i++) Files.createFile(root.toPath().resolve("cache-" + i));
        File temporary = Files.createFile(root.toPath().resolve("incoming.tmp")).toFile();

        cache.trimCache(root, null);

        assertTrue(temporary.isFile());
        assertEquals(49, root.listFiles().length);
    }

    @Test public void toleratesFilesThatDisappearDuringCleanup() {
        CountingFile[] files = new CountingFile[49];
        for (int i = 0; i < files.length - 1; i++)
            files[i] = new CountingFile("live-" + i, 100 - i, 1);
        CountingFile gone = files[48] = new CountingFile("gone", 1, 1);
        gone.vanished = true;

        trim(files, null);

        assertEquals(1, gone.modifiedCalls);
        assertEquals(1, gone.lengthCalls);
        assertEquals(1, gone.deleteCalls);
        assertTrue(gone.deleted);
    }
}
