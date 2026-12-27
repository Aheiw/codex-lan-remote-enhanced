package dev.codexlan.remote;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.widget.TextView;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import org.junit.Test;

public class RenderUpdatesTest {
    private static final class Label extends TextView {
        CharSequence text = "", description;
        int descriptions;

        Label() { super(null); }
        @Override public CharSequence getText() { return text; }
        @Override public CharSequence getContentDescription() { return description; }
        @Override public void setContentDescription(CharSequence value) {
            description = new StringBuilder(value);
            descriptions++;
        }
    }

    @Test public void unchangedLabelsSkipWritesButRouteChangesStillRender() {
        Label label = new Label();
        for (int i = 0; i < 32; i++) {
            String value = NetworkSettings.connectionLabel("busy", "lan", true, null);
            assertEquals(i == 0, UiKit.setPlainText(label, value));
            // The local Android test JAR does not retain TextView.setText calls.
            label.text = new StringBuilder(value);
            UiKit.setDescription(label, value + " switch");
        }
        assertEquals(1, label.descriptions);
        String next = NetworkSettings.connectionLabel("busy", "easytier", true, null);
        assertTrue(UiKit.setPlainText(label, next));
        label.text = next;
        assertTrue(UiKit.setPlainText(label, ""));
    }

    @Test public void descriptionsCanChangeWithoutChangingVisibleText() {
        Label label = new Label();
        label.text = "--";
        for (String provider : new String[]{"one", "two", "two"}) {
            assertFalse(UiKit.setPlainText(label, "--"));
            UiKit.setDescription(label, provider);
        }
        assertEquals(2, label.descriptions);
        assertEquals("two", label.getContentDescription().toString());
    }

    @Test public void readFramesOnlyEditExistingMarksAndCheckAgainAfterNewNotifications() {
        Map<String, String> marks = new HashMap<>();
        int[] edits = {0}, applies = {0};
        SharedPreferences prefs = (SharedPreferences) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[]{SharedPreferences.class, SharedPreferences.Editor.class}, (proxy, method, args) -> switch (method.getName()) {
                case "contains" -> marks.containsKey(args[0]);
                case "getString" -> marks.getOrDefault(args[0], (String) args[1]);
                case "edit" -> { edits[0]++; yield proxy; }
                case "putString" -> { marks.put((String) args[0], (String) args[1]); yield proxy; }
                case "remove" -> { marks.remove(args[0]); yield proxy; }
                case "apply" -> { applies[0]++; yield null; }
                default -> throw new AssertionError(method);
            });
        ContextWrapper context = new ContextWrapper(null) {
            @Override public SharedPreferences getSharedPreferences(String name, int mode) { return prefs; }
        };
        ConversationUnread.markUnread(context, "two", "chat", "other", "");
        ConversationUnread.markUnread(context, "one", "background", "other", "");
        for (String turn : new String[]{"first", "second"}) {
            ConversationUnread.markUnread(context, "one", "chat", turn, "");
            assertTrue(ConversationUnread.isUnread(context, "one", "chat"));
            int before = edits[0];
            for (int i = 0; i < 32; i++) ConversationUnread.markRead(context, "one", "chat");
            assertEquals(before + 1, edits[0]);
            assertEquals(edits[0], applies[0]);
            assertFalse(ConversationUnread.isUnread(context, "one", "chat"));
        }
        assertTrue(ConversationUnread.isUnread(context, "two", "chat"));
        assertTrue(ConversationUnread.isUnread(context, "one", "background"));
    }
}
