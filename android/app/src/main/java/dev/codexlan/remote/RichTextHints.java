package dev.codexlan.remote;

import java.lang.ref.WeakReference;
import java.util.Arrays;

/** UI-thread hints only. Never retain a view, file binding, or the message body. */
final class RichTextHints {
    static final class Hint extends WeakReference<String> {
        final String key;
        final String heightHash;

        Hint(String key, String text) {
            super(text);
            this.key = key;
            heightHash = MessageBody.needsRich(text) ? MessageBody.fnv1a64Hex(text) : null;
        }
    }

    private final Hint[] slots = new Hint[32];
    private String computer = "";

    Hint lookup(String owner, String key, String text) {
        if (!computer.equals(owner)) {
            clear();
            computer = owner;
        }
        if (text.length() < 512 || owner.isEmpty() || key.isEmpty() || key.length() > 256) return null;
        int code = key.hashCode();
        int index = (code ^ (code >>> 16)) & (slots.length - 1);
        Hint prior = slots[index];
        if (prior != null && key.equals(prior.key) && text.equals(prior.get())) return prior;
        return slots[index] = new Hint(key, text);
    }

    void clear() {
        Arrays.fill(slots, null);
        computer = "";
    }
}
