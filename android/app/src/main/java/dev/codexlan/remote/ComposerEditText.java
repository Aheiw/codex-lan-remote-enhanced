package dev.codexlan.remote;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.ContentInfo;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputConnectionWrapper;
import android.view.inputmethod.InputContentInfo;
import android.widget.EditText;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** EditText supporting direct image paste from clipboard and soft keyboards. */
final class ComposerEditText extends EditText {
    interface ImageReceiver {
        boolean onImages(List<Uri> uris, Runnable onEachDone);
    }

    private static final String[] IMAGE_MIMES = {"image/*", "image/png", "image/jpeg", "image/webp", "image/gif"};
    private final ImageReceiver receiver;
    java.util.function.BooleanSupplier dismissMenu;

    @Override public boolean onKeyPreIme(int code, android.view.KeyEvent event) {
        if (code == android.view.KeyEvent.KEYCODE_BACK && event.getAction() == android.view.KeyEvent.ACTION_UP
                && dismissMenu != null && dismissMenu.getAsBoolean()) return true;
        return super.onKeyPreIme(code, event);
    }

    ComposerEditText(Context context, ImageReceiver receiver) {
        super(context);
        this.receiver = receiver;
        if (Build.VERSION.SDK_INT >= 31) {
            setOnReceiveContentListener(IMAGE_MIMES, (view, payload) -> {
                ClipData clip = payload.getClip();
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

    @Override public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
        InputConnection base = super.onCreateInputConnection(outAttrs);
        if (base == null) return null;
        if (Build.VERSION.SDK_INT < 31) {
            outAttrs.contentMimeTypes = IMAGE_MIMES;
            return new InputConnectionWrapper(base, true) {
                @Override public boolean commitContent(InputContentInfo inputContentInfo, int flags, Bundle opts) {
                    if (inputContentInfo != null) {
                        boolean granted = false;
                        if ((flags & InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION) != 0) {
                            try {
                                inputContentInfo.requestPermission();
                                granted = true;
                            } catch (Exception ignored) {
                                return false;
                            }
                        }
                        Runnable release = granted ? inputContentInfo::releasePermission : null;
                        if (receiver.onImages(Collections.singletonList(inputContentInfo.getContentUri()), release)) {
                            return true;
                        }
                        if (release != null) release.run();
                    }
                    return super.commitContent(inputContentInfo, flags, opts);
                }
            };
        }
        return base;
    }

    @Override public boolean onTextContextMenuItem(int id) {
        if (Build.VERSION.SDK_INT < 31 && (id == android.R.id.paste || id == android.R.id.pasteAsPlainText)) {
            ClipboardManager clipboard = (ClipboardManager) getContext().getSystemService(Context.CLIPBOARD_SERVICE);
            ClipData clip = clipboard == null ? null : clipboard.getPrimaryClip();
            if (clip != null) {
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
