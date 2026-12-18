package dev.codexlan.remote;

final class SummaryReveal {
    private SummaryReveal() {}

    static int advance(CharSequence text, int visible, long elapsedMillis, int charactersPerSecond) {
        int total = text == null ? 0 : text.length();
        if (visible >= total) return total;
        long step = Math.max(1, Math.max(1, elapsedMillis) * Math.max(1, charactersPerSecond) / 1000);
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
