package dev.codexlan.remote;

final class SummaryReveal {
    private static final long MAX_TICK_MILLIS = 80;

    private SummaryReveal() {}

    static int speed(int remaining) {
        return Math.max(55, Math.min(600, remaining / 2));
    }

    static int retainVisible(CharSequence previous, CharSequence next, int visible) {
        if (next == null) return 0;
        int oldLength = previous == null ? 0 : previous.length();
        int nextLength = next.length();
        int common = 0;
        while (common < oldLength && common < nextLength) {
            int oldCodePoint = Character.codePointAt(previous, common);
            int nextCodePoint = Character.codePointAt(next, common);
            if (oldCodePoint != nextCodePoint) break;
            int width = Character.charCount(oldCodePoint);
            common += width;
        }
        return Math.min(Math.max(0, visible), common);
    }

    static int advance(CharSequence text, int visible, long elapsedMillis, int charactersPerSecond) {
        int total = text == null ? 0 : text.length();
        if (visible >= total) return total;
        // A suspended main looper must not drain the whole summary in its first tick.
        long elapsed = Math.min(MAX_TICK_MILLIS, Math.max(1, elapsedMillis));
        long step = Math.max(1, elapsed * Math.max(1, charactersPerSecond) / 1000);
        return boundary(text, (int) Math.min(total, visible + step));
    }

    static int boundary(CharSequence text, int index) {
        if (text == null) return 0;
        int end = Math.max(0, Math.min(text.length(), index));
        if (end > 0 && end < text.length()
            && Character.isHighSurrogate(text.charAt(end - 1))
            && Character.isLowSurrogate(text.charAt(end))) {
            end++;
        }
        return end;
    }
}
