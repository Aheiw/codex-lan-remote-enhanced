package dev.codexlan.remote;

import android.graphics.Typeface;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

final class FileChangeList extends BaseAdapter {
    private final UiKit ui;
    private List<FileChanges.Turn> turns = Collections.emptyList();
    private final List<Object> items = new ArrayList<>();

    FileChangeList(UiKit ui) { this.ui = ui; }

    boolean contains(FileChanges.Edit edit) { return items.contains(edit); }

    void update(List<ChatRows.Row> rows) {
        List<FileChanges.Turn> next = FileChanges.collect(rows);
        if (next.equals(turns)) return;
        turns = next;
        items.clear();
        for (FileChanges.Turn turn : turns) {
            items.add(turn);
            items.addAll(turn.edits());
        }
        notifyDataSetChanged();
    }

    @Override public int getCount() { return items.size(); }
    @Override public Object getItem(int position) {
        return position >= 0 && position < items.size() ? items.get(position) : null;
    }
    @Override public long getItemId(int position) { return position; }
    @Override public int getViewTypeCount() { return 2; }
    @Override public int getItemViewType(int position) { return getItem(position) instanceof FileChanges.Turn ? 0 : 1; }
    @Override public boolean areAllItemsEnabled() { return false; }
    @Override public boolean isEnabled(int position) {
        return getItem(position) instanceof FileChanges.Edit edit && !edit.diff().isEmpty();
    }

    private TextView line(int size, int color) {
        TextView view = ui.text("", size, color);
        view.setTextIsSelectable(false);
        view.setSingleLine(true);
        view.setEllipsize(TextUtils.TruncateAt.END);
        view.setPadding(0, 0, 0, 0);
        return view;
    }

    @Override public View getView(int position, View reuse, ViewGroup parent) {
        Object item = getItem(position);
        if (item == null) return ui.vertical();
        if (item instanceof FileChanges.Turn turn) {
            TextView title = reuse instanceof TextView text ? text : line(14, ui.foreground);
            title.setPadding(ui.dp(8), ui.dp(18), ui.dp(8), ui.dp(8));
            title.setTypeface(null, Typeface.BOLD);
            title.setText(turn.title());
            return title;
        }
        FileChanges.Edit edit = (FileChanges.Edit) item;
        LinearLayout row = reuse instanceof LinearLayout layout && layout.getChildCount() == 3 ? layout : null;
        if (row == null) {
            row = ui.vertical();
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(ui.dp(8), ui.dp(8), ui.dp(8), ui.dp(8));
            row.setMinimumHeight(ui.dp(64));
            row.addView(line(15, ui.accent));
            TextView path = line(12, ui.muted);
            path.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            row.addView(path);
            TextView summary = ui.text("", 12, ui.muted);
            summary.setTextIsSelectable(false);
            summary.setPadding(0, 0, 0, 0);
            row.addView(summary);
        }
        TextView name = (TextView) row.getChildAt(0);
        TextView path = (TextView) row.getChildAt(1);
        TextView summary = (TextView) row.getChildAt(2);
        row.setTag(edit);
        name.setText(edit.name());
        name.setTextColor(isEnabled(position) ? ui.accent : ui.foreground);
        path.setText(edit.path());
        path.setVisibility(edit.path().isEmpty() || edit.path().equals(edit.name()) ? View.GONE : View.VISIBLE);
        summary.setText(edit.summary());
        return row;
    }
}
