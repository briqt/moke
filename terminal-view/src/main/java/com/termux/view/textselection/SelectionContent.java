package com.termux.view.textselection;

import java.util.List;

/** Host-provided selection and localized actions for the floating toolbar. */
public abstract class SelectionContent {
    public final int firstRow, firstCol, lastRow, lastCol;
    public final String entityText;

    protected SelectionContent(int firstRow, int firstCol, int lastRow, int lastCol, String entityText) {
        this.firstRow = firstRow;
        this.firstCol = firstCol;
        this.lastRow = lastRow;
        this.lastCol = lastCol;
        this.entityText = entityText;
    }

    public static final class Item {
        public final int id;
        public final String title;
        public final boolean paste, usesSelectedText;

        public Item(int id, String title, boolean paste, boolean usesSelectedText) {
            this.id = id;
            this.title = title;
            this.paste = paste;
            this.usesSelectedText = usesSelectedText;
        }
    }

    /** Whether the host presents its own entity action card instead of the native floating ActionMode. */
    public boolean hostShowsActions() {
        return false;
    }

    /** Flat triples [row, startCol, endColInclusive, ...] for exact per-row selection highlight, or null. */
    public int[] rowSpans() {
        return null;
    }

    /** Notifies the host once when handle movement actually changes the initial selection into a user-adjusted free selection. */
    public void onFreeSelection() {}

    /** Notifies the host when text selection mode ends so any selection-scoped listeners can be detached. */
    public void onDismiss() {}

    /** Request a clear. The drawn frame determines when the handles and toolbar close. */
    public void onDismissTap() {}

    /**
     * For a selection the engine holds: a handle was dragged to view pixel (x, y), and [scrolled] when that moved
     * the viewport. Endpoints follow drawn frames.
     */
    public void onHandleDragged(boolean startHandle, float x, float y, boolean scrolled) {}

    /**
     * For a selection the engine holds: handle a menu click entirely, checking the item before the selection
     * closes. False when not handled here.
     */
    public boolean click(int id, boolean free) {
        return false;
    }

    public abstract boolean isCurrent();
    public abstract List<Item> actions(boolean free);
    public abstract void perform(int id, boolean free, String selectedText);
}
