package dev.codexlan.remote;

import java.nio.charset.StandardCharsets;
import org.junit.Test;
import static org.junit.Assert.*;

public class PreviewNameTest {
    @Test public void preservesExtensionWithinFilesystemByteLimit() {
        String name = ChatFiles.previewName("draft", "同步测试".repeat(60) + ".html");
        assertTrue(name.getBytes(StandardCharsets.UTF_8).length <= 255);
        assertTrue(name.endsWith("同步测试.html"));
    }

    @Test public void scopesIdenticalNamesToTheirTransferAndRemovesSeparators() {
        String first = ChatFiles.previewName("first", "../dir\\page.htm");
        assertTrue(first.matches("[a-f0-9]{64}-\\.\\._dir_page\\.htm"));
        assertNotEquals(first, ChatFiles.previewName("second", "../dir\\page.htm"));
        assertTrue(ChatFiles.previewName("blank", "").endsWith("-file"));
    }
}
