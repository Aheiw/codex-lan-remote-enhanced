package dev.codexlan.remote;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.Editable;
import android.view.ContentInfo;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputConnectionWrapper;
import android.view.inputmethod.InputContentInfo;
import android.widget.EditText;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/** Accept explicit clipboard pastes and IME commits verified against the current clip. */
final class ComposerEditText extends EditText {
    interface ImageReceiver {
        boolean onImages(List<Uri> uris, Runnable onEachDone);
    }

    private static final String[] IMAGE_MIMES = {"image/*", "image/png", "image/jpeg", "image/webp", "image/gif"};
    private final ImageReceiver receiver;
    private final Predicate<String> textReceiver;
    private boolean nativeMenuPaste;
    private InputConnection activeConnection;
    private PastedText.ImeRun imeRun;
    private final Runnable expireSelection = this::resetImeRun;
    BooleanSupplier dismissMenu;

    @Override public boolean onKeyPreIme(int code, android.view.KeyEvent event) {
        if (code == android.view.KeyEvent.KEYCODE_BACK && event.getAction() == android.view.KeyEvent.ACTION_UP
                && dismissMenu != null && dismissMenu.getAsBoolean()) return true;
        return super.onKeyPreIme(code, event);
    }

    ComposerEditText(Context context, ImageReceiver receiver, Predicate<String> textReceiver) {
        super(context);
        this.receiver = receiver;
        this.textReceiver = textReceiver;
        if (Build.VERSION.SDK_INT >= 31) {
            String[] mimes = java.util.Arrays.copyOf(IMAGE_MIMES, IMAGE_MIMES.length + 2);
            mimes[IMAGE_MIMES.length] = ClipDescription.MIMETYPE_TEXT_PLAIN;
            mimes[IMAGE_MIMES.length + 1] = ClipDescription.MIMETYPE_TEXT_HTML;
            setOnReceiveContentListener(mimes, (view, payload) -> {
                resetImeRun();
                ClipData clip = payload.getClip();
                if (!nativeMenuPaste && payload.getSource() == ContentInfo.SOURCE_CLIPBOARD && pasteText(clip)) return null;
                if (!nativeMenuPaste && payload.getSource() == ContentInfo.SOURCE_INPUT_METHOD
                        && pasteFromIme(singleText(clip))) return null;
                List<Uri> images = extractImageUris(context, clip);
                if (images.isEmpty()) return payload;
                receiver.onImages(images, null);
                List<ClipData.Item> remainingItems = new ArrayList<>();
                for (int i = 0; i < clip.getItemCount(); i++) {
                    ClipData.Item item = clip.getItemAt(i);
                    if (item != null && (item.getUri() == null || !isImageItem(context, item, clip.getDescription()))) {
                        remainingItems.add(item);
                    }
                }
                if (remainingItems.isEmpty()) return null;
                ClipData kept = new ClipData(clip.getDescription(), remainingItems.get(0));
                for (int i = 1; i < remainingItems.size(); i++) kept.addItem(remainingItems.get(i));
                return new ContentInfo.Builder(kept, payload.getSource())
                    .setFlags(payload.getFlags())
                    .setLinkUri(payload.getLinkUri())
                    .setExtras(payload.getExtras())
                    .build();
            });
        }
    }

    private static CharSequence singleText(ClipData clip) {
        // Leave mixed clips to the image and native text handlers. Never resolve a URI as text.
        if (clip == null || clip.getItemCount() != 1 || clip.getDescription() == null) return null;
        var extras = clip.getDescription().getExtras();
        if (extras != null && extras.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE)) return null;
        ClipData.Item item = clip.getItemAt(0);
        return item != null && item.getUri() == null && item.getIntent() == null ? item.getText() : null;
    }

    private ClipData primaryClip() {
        try {
            ClipboardManager clipboard = (ClipboardManager) getContext().getSystemService(Context.CLIPBOARD_SERVICE);
            return clipboard == null ? null : clipboard.getPrimaryClip();
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private boolean pasteText(ClipData clip) {
        return isAttachedToWindow() && PastedText.offer(singleText(clip), textReceiver);
    }

    private boolean acceptsIme() {
        return isAttachedToWindow() && isFocused() && BaseInputConnection.getComposingSpanStart(getText()) < 0;
    }

    private boolean pasteFromIme(CharSequence text) {
        return text != null && acceptsIme()
            && PastedText.offerIme(text, () -> singleText(primaryClip()), textReceiver);
    }

    void resetImeRun() {
        if (imeRun != null && !imeRun.replaced.isEmpty()) removeCallbacks(expireSelection);
        imeRun = null;
    }

    @Override protected void onFocusChanged(boolean focused, int direction, android.graphics.Rect previous) {
        if (!focused) resetImeRun();
        super.onFocusChanged(focused, direction, previous);
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        if (!focused) resetImeRun();
        super.onWindowFocusChanged(focused);
    }

    @Override protected void onSelectionChanged(int start, int end) {
        if (imeRun != null && !imeRun.continuesAt(start, end, SystemClock.uptimeMillis())) resetImeRun();
        super.onSelectionChanged(start, end);
    }

    @Override protected void onTextChanged(CharSequence text, int start, int before, int count) {
        if (imeRun != null && !imeRun.continuesAfterEdit(start, before, count, SystemClock.uptimeMillis())) {
            resetImeRun();
        }
        super.onTextChanged(text, start, before, count);
    }

    @Override public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
        resetImeRun();
        InputConnection base = super.onCreateInputConnection(outAttrs);
        if (Build.VERSION.SDK_INT < 31) outAttrs.contentMimeTypes = IMAGE_MIMES;
        activeConnection = base == null ? null : Build.VERSION.SDK_INT >= 33
            ? new AttributedConnection(base) : new ComposerConnection(base);
        return activeConnection;
    }

    private class ComposerConnection extends InputConnectionWrapper {
        ComposerConnection(InputConnection base) { super(base, false); }

        @Override public boolean commitText(CharSequence text, int position) {
            return commit(text, position, () -> super.commitText(text, position));
        }

        final boolean commit(CharSequence text, int position, BooleanSupplier insert) {
            if (activeConnection != this || text == null || !acceptsIme()) {
                resetImeRun();
                return insert.getAsBoolean();
            }
            // Some keyboards send empty commits between chunks. Let the editor handle them
            // without extending the timeout. Any edit or cursor movement still cancels the run.
            if (text.length() == 0) {
                boolean handled = insert.getAsBoolean();
                if (!handled) resetImeRun();
                return handled;
            }
            PastedText.ImeRun previous = imeRun;
            resetImeRun();
            Editable draft = getText();
            int anchor = getSelectionStart(), cursor = getSelectionEnd();
            long now = SystemClock.uptimeMillis();
            boolean append = position == 1 && previous != null && previous.continuesAt(anchor, cursor, now);
            boolean probe = (!append || !previous.waiting()) && PastedText.possibleIme(text, 0, text.length());
            CharSequence clip = probe ? singleText(primaryClip()) : null;
            if (probe && PastedText.offerRange(text, 0, text.length(), clip, textReceiver)) return true;
            if (probe && (clip == null || clip.length() <= text.length())) return insert.getAsBoolean();
            if (position != 1 || anchor < 0 || cursor < 0) return insert.getAsBoolean();

            int end = Math.min(anchor, cursor) + text.length();
            PastedText.ImeRun run = append ? previous : new PastedText.ImeRun(draft, anchor, cursor);
            int expectedLength = draft.length() - Math.abs(anchor - cursor) + text.length();
            if (!insert.getAsBoolean()) return false;
            if (activeConnection != this || draft != getText() || draft.length() != expectedLength
                    || getSelectionStart() != end || getSelectionEnd() != end || !acceptsIme()) return true;

            // Let partial commits stay editable. Undo just their insertion once the entire clip matches.
            run.advance(draft, end, now);
            if (!run.waiting() && PastedText.possibleIme(draft, run.start(), end)) {
                if (!probe) clip = singleText(primaryClip());
                run = run.matchingRun(draft, clip);
                if (run == null) return true;
                if (run.complete()) {
                    // A pending prefix skips the direct probe, even if this commit is a full retry.
                    boolean alreadyOffered = probe && run.start() == Math.min(anchor, cursor);
                    if (!alreadyOffered && textReceiver.test(clip.toString())) {
                        draft.replace(run.start(), end, run.replaced);
                        ComposerEditText.this.setSelection(run.anchor, run.cursor);
                    }
                    return true;
                }
            }
            imeRun = run;
            if (!run.replaced.isEmpty()) postDelayed(expireSelection, PastedText.ImeRun.WINDOW_MS);
            return true;
        }

        @Override public void closeConnection() {
            if (activeConnection == this) {
                resetImeRun();
                activeConnection = null;
            }
            super.closeConnection();
        }

        @Override public boolean commitContent(InputContentInfo content, int flags, Bundle opts) {
            resetImeRun();
            if (Build.VERSION.SDK_INT < 31 && content != null) {
                Runnable release = null;
                if ((flags & InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION) != 0) {
                    try {
                        content.requestPermission();
                        release = content::releasePermission;
                    } catch (Exception ignored) {
                        return false;
                    }
                }
                if (receiver.onImages(Collections.singletonList(content.getContentUri()), release)) return true;
                if (release != null) release.run();
            }
            return super.commitContent(content, flags, opts);
        }
    }

    @android.annotation.TargetApi(33)
    private final class AttributedConnection extends ComposerConnection {
        AttributedConnection(InputConnection base) { super(base); }

        @Override public boolean commitText(CharSequence text, int position, android.view.inputmethod.TextAttribute attributes) {
            return commit(text, position, () -> super.commitText(text, position, attributes));
        }

        @android.annotation.TargetApi(34)
        @Override public boolean replaceText(int start, int end, CharSequence text, int position,
                                             android.view.inputmethod.TextAttribute attributes) {
            if (Math.min(start, end) == Math.min(getSelectionStart(), getSelectionEnd())
                    && Math.max(start, end) == Math.max(getSelectionStart(), getSelectionEnd())) {
                return commit(text, position, () -> super.replaceText(start, end, text, position, attributes));
            }
            resetImeRun();
            return super.replaceText(start, end, text, position, attributes);
        }
    }

    @Override public boolean onTextContextMenuItem(int id) {
        resetImeRun();
        if (id == android.R.id.paste || id == android.R.id.pasteAsPlainText) {
            ClipData clip = primaryClip();
            if (pasteText(clip)) return true;
            if (Build.VERSION.SDK_INT < 31 && clip != null) {
                List<Uri> images = extractImageUris(getContext(), clip);
                if (!images.isEmpty()) {
                    receiver.onImages(images, null);
                    boolean hasText = false;
                    for (int i = 0; i < clip.getItemCount(); i++) {
                        CharSequence text = clip.getItemAt(i).getText();
                        if (text != null && text.length() > 0) {
                            hasText = true;
                            break;
                        }
                    }
                    if (!hasText) return true;
                }
            }
            // Some menu implementations skip receive-content; others call it synchronously.
            nativeMenuPaste = true;
            try {
                return super.onTextContextMenuItem(id);
            } finally {
                nativeMenuPaste = false;
            }
        }
        return super.onTextContextMenuItem(id);
    }

    static List<Uri> extractImageUris(Context context, ClipData clip) {
        List<Uri> uris = new ArrayList<>();
        if (clip == null) return uris;
        ClipDescription description = clip.getDescription();
        for (int i = 0; i < clip.getItemCount(); i++) {
            ClipData.Item item = clip.getItemAt(i);
            if (item != null && item.getUri() != null && isImageItem(context, item, description)) {
                uris.add(item.getUri());
            }
        }
        return uris;
    }

    static boolean isImageItem(Context context, ClipData.Item item, ClipDescription description) {
        if (item == null || item.getUri() == null) return false;
        String type = null;
        try {
            type = context.getContentResolver().getType(item.getUri());
        } catch (Exception ignored) {}
        if (type != null && type.toLowerCase(java.util.Locale.ROOT).startsWith("image/")) return true;
        return description != null && description.hasMimeType("image/*");
    }
}
