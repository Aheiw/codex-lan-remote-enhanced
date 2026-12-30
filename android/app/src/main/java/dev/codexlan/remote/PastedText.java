package dev.codexlan.remote;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InterruptedIOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.BitSet;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

final class PastedText {
    static final int MIN_CODE_POINTS = 2000;

    private PastedText() {}

    static boolean offer(CharSequence text, Predicate<String> attach) {
        return eligible(text) && attach.test(text.toString());
    }

    static boolean offerIme(CharSequence text, Supplier<CharSequence> clipboard, Predicate<String> attach) {
        // IMEs also commit dictation, completions and ordinary keystrokes.
        if (text == null || !possibleIme(text, 0, text.length())) return false;
        return offerRange(text, 0, text.length(), clipboard.get(), attach);
    }

    static boolean offerRange(CharSequence draft, int start, int end, CharSequence clip, Predicate<String> attach) {
        int length = end - start;
        return clip != null && clip.length() >= length && clip.length() <= 2L * length
            && matchPrefix(draft, start, end, clip) == clip.length() && offer(clip, attach);
    }

    // Return clipboard units consumed on success, or the negative number of draft units checked.
    private static int matchPrefix(CharSequence draft, int start, int end, CharSequence clip) {
        int next = 0;
        for (int i = start; i < end; i++) {
            char c = draft.charAt(i);
            if (next >= clip.length()) return -(i - start + 1);
            if (c == '\n' && clip.charAt(next) == '\r') next++;
            if (next >= clip.length() || c != clip.charAt(next++)) return -(i - start + 1);
        }
        return next;
    }

    static boolean eligible(CharSequence text) {
        return text != null && text.length() >= MIN_CODE_POINTS && enoughText(text, 0, text.length(), false);
    }

    static boolean possibleIme(CharSequence text, int start, int end) {
        // A normalized LF may represent two code points. The final threshold always uses the original.
        return 2L * (end - start) >= MIN_CODE_POINTS && enoughText(text, start, end, true);
    }

    private static boolean enoughText(CharSequence text, int start, int end, boolean allowCrLf) {
        boolean visible = false;
        int count = 0;
        for (int i = start; i < end;) {
            int cp = Character.codePointAt(text, i);
            if (allowCrLf && cp == '\n' && (i == start || text.charAt(i - 1) != '\r')) count++;
            i += Character.charCount(cp);
            visible |= !Character.isWhitespace(cp) && !Character.isSpaceChar(cp);
            if (++count >= MIN_CODE_POINTS && visible) return true;
        }
        return false;
    }

    static final class ImeRun {
        static final int WINDOW_MS = 1000;
        final int anchor, cursor;
        final String replaced;
        private int end, remaining;
        private BitSet boundaries;
        private boolean complete;
        private long lastCommit;

        ImeRun(CharSequence draft, int anchor, int cursor) {
            this.anchor = anchor;
            this.cursor = cursor;
            end = start();
            replaced = anchor == cursor ? "" :
                draft.subSequence(Math.min(anchor, cursor), Math.max(anchor, cursor)).toString();
        }

        int start() { return Math.min(anchor, cursor); }

        boolean continuesAt(int anchor, int cursor, long now) {
            return anchor == end && cursor == end && now >= lastCommit && now - lastCommit <= WINDOW_MS;
        }

        boolean continuesAfterEdit(int start, int removed, int added, long now) {
            return removed == 0 && added == 0 && continuesAt(start, start, now);
        }

        boolean waiting() { return remaining > 0; }
        boolean complete() { return complete; }

        void advance(CharSequence draft, int nextEnd, long now) {
            if (waiting()) remaining -= normalizedLength(draft, end, nextEnd);
            // A retry can start even while we are waiting for the rest of a partial paste.
            if (end > start()) {
                if (boundaries == null) boundaries = new BitSet();
                boundaries.set(end - start());
            }
            end = nextEnd;
            lastCommit = now;
        }

        // A prompt may have been typed immediately before the paste. Only start at a commit boundary.
        ImeRun matchingRun(CharSequence draft, CharSequence clip) {
            if (!eligible(clip)) return null;
            // An overrun of N normalized units skips at least N raw units before a retry.
            int first = Math.max(-remaining, end - start() - clip.length());
            if (first > 0 && boundaries == null) return null;
            int offset = first > 0 ? boundaries.nextSetBit(first) : 0;
            int last = end - start() - 1;
            long remainingChecks = end - start();
            while (offset >= 0 && offset <= last) {
                int from = start() + offset;
                int consumed = matchPrefix(draft, from, end, clip);
                if (consumed >= 0) {
                    ImeRun match = offset == 0 ? this : new ImeRun(draft, from, from);
                    match.end = end;
                    match.lastCommit = lastCommit;
                    match.complete = consumed == clip.length();
                    // The prompt may repeat the first line. Keep later commit boundaries until
                    // the full clipboard can distinguish the real start from that prefix.
                    if (offset > 0 && !match.complete) match.boundaries = boundaries.get(offset, end - start());
                    match.remaining = normalizedLength(clip, consumed, clip.length());
                    return match;
                }
                offset = boundaries == null ? -1 : boundaries.nextSetBit(offset + 1);
                // After one draft's worth of mismatches, only check boundaries that could
                // hold a complete paste. Repeated chunks can otherwise rescan the whole draft.
                if (remainingChecks > 0) {
                    remainingChecks += consumed;
                    if (remainingChecks <= 0 && offset >= 0) last = latestFullStart(draft, clip) - start();
                }
            }
            return null;
        }

        private int latestFullStart(CharSequence draft, CharSequence clip) {
            if (draft.charAt(end - 1) != clip.charAt(clip.length() - 1)) return -1;
            // CRLF folding never changes the number of non-CR characters in a full paste.
            int required = 0;
            for (int i = 0; i < clip.length(); i++) {
                if (clip.charAt(i) != '\r') required++;
            }
            int from = end;
            while (required > 0 && from > start()) {
                if (draft.charAt(--from) != '\r') required--;
            }
            return Math.min(from, end - normalizedLength(clip, 0, clip.length()));
        }

        private static int normalizedLength(CharSequence text, int start, int end) {
            int length = end - start;
            for (int i = Math.max(1, start); i < end; i++) {
                if (text.charAt(i) == '\n' && text.charAt(i - 1) == '\r') length--;
            }
            return length;
        }
    }

    record Selection(String draft, int start, int end) {
        static Selection capture(String draft, int anchor, int cursor) {
            int start = anchor == cursor ? 0 : Math.min(anchor, cursor);
            int end = anchor == cursor ? draft.length() : Math.max(anchor, cursor);
            if (start < 0 || end > draft.length() || end - start < MIN_CODE_POINTS
                    || Character.isLowSurrogate(draft.charAt(start))
                    || Character.isHighSurrogate(draft.charAt(end - 1))) return null;
            Selection selection = new Selection(draft, start, end);
            return eligible(selection.text()) ? selection : null;
        }

        String text() { return draft.substring(start, end); }
        boolean whole() { return start == 0 && end == draft.length(); }
    }

    static String write(File file, String text, BooleanSupplier cancelled) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        // Keep one encoder across chunks so a split surrogate pair survives intact.
        try (var output = new DigestOutputStream(new FileOutputStream(file), digest);
             var writer = new OutputStreamWriter(output, StandardCharsets.UTF_8.newEncoder())) {
            char[] block = new char[Math.min(8192, text.length())];
            for (int start = 0; start < text.length();) {
                InteractionPriority.yieldTransfer();
                if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                int length = Math.min(block.length, text.length() - start);
                text.getChars(start, start + length, block, 0);
                writer.write(block, 0, length);
                start += length;
            }
        } catch (Exception error) {
            file.delete();
            throw error;
        }
        return Digests.hex(digest.digest());
    }
}
