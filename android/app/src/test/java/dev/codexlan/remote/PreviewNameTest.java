package dev.codexlan.remote;

import java.nio.charset.StandardCharsets;
import org.junit.Test;
import static org.junit.Assert.*;

public class PreviewNameTest {
    @Test public void digestsKeepLowercasePaddedHex() {
        byte[] all = new byte[256];
        StringBuilder expected = new StringBuilder();
        for (int i = 0; i < all.length; i++) {
            all[i] = (byte) i;
            expected.append(String.format(java.util.Locale.ROOT, "%02x", i));
        }
        assertEquals(expected.toString(), Digests.hex(all));
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", Digests.sha256("abc"));
    }

    @Test public void keepsExistingNamesAcrossCodePointAndByteBoundaries() {
        for (String prefix : new String[]{"a", "\u00e9", "文", "\ud840\udc00", "a文\u00e9\ud840\udc00"}) {
            for (int n : new int[]{0, 46, 47, 61, 62, 93, 94, 116, 117, 240}) {
                String name = prefix.repeat(n) + ".pdf";
                int start = name.offsetByCodePoints(name.length(), -Math.min(120, name.codePointCount(0, name.length())));
                while (name.substring(start).getBytes(StandardCharsets.UTF_8).length > 190)
                    start = name.offsetByCodePoints(start, 1);
                assertEquals(Digests.sha256("draft") + "-" + name.substring(start), ChatFiles.previewName("draft", name));
            }
        }
    }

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
