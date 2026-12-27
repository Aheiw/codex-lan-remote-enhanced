package dev.codexlan.remote;

import android.content.Context;
import android.content.SharedPreferences;

final class ConversationUnread {
    private static final String PREFERENCES = "conversationUnread";

    private ConversationUnread() {}

    static boolean shouldMarkUnread(String threadId, String selectedThreadId) {
        return threadId != null && !threadId.isEmpty() && !threadId.equals(selectedThreadId);
    }

    static String turnId(Context context, String computer, String threadId) {
        if (context == null || computer == null || computer.isEmpty() || threadId == null || threadId.isEmpty()) return "";
        return turnId(preferences(context), key(computer, threadId));
    }

    static String turnId(SharedPreferences prefs, String key) {
        return key.isEmpty() ? "" : prefs.getString(key, "");
    }

    static boolean isUnread(Context context, String computer, String threadId) {
        return !turnId(context, computer, threadId).isEmpty();
    }

    static void markUnread(Context context, String computer, String threadId, String turnId, String selectedThreadId) {
        if (context == null || computer == null || computer.isEmpty()
                || !shouldMarkUnread(threadId, selectedThreadId) || turnId == null || turnId.isEmpty()) return;
        preferences(context).edit().putString(key(computer, threadId), turnId).apply();
    }

    static void markRead(Context context, String computer, String threadId) {
        if (context == null || computer == null || computer.isEmpty() || threadId == null || threadId.isEmpty()) return;
        SharedPreferences prefs = preferences(context);
        String key = key(computer, threadId);
        if (prefs.contains(key)) prefs.edit().remove(key).apply();
    }

    static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
    }

    static String key(String computer, String threadId) {
        if (computer == null || computer.isEmpty() || threadId == null || threadId.isEmpty()) return "";
        return computer + ":" + threadId;
    }
}
