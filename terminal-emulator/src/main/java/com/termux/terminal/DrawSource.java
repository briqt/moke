package com.termux.terminal;

/**
 * Published, read-only window, borrowed on the owner thread for one draw. Rows and runs
 * may reuse a cursor: never retain them (or write to their UTF-16 storage). All column
 * and text intervals are half open. A wide glyph owns its trailing column.
 */
public interface DrawSource extends AutoCloseable {
    int BLOCK = 0, UNDERLINE = 1, BAR = 2;
    int BOLD = 1, ITALIC = 2, STRIKE = 4, INVISIBLE = 8, BLINK = 16;
    int SELECTED = 1, MATCH = 2, FOCUS = 4, TAP = 8;
    int TEXT = 0, GLYPH = 8;

    /** A stale selection or tap was discarded while preparing this draw. */
    default boolean overlayDiscarded() { return false; }

    /** The engine-held selection this window shows, zero when none. */
    default long selectionId() { return 0; }
    default long selectionRevision() { return 0; }
    /** 0 none, 1 range, 2 entity, 3 tap. */
    default int selectionKind() { return 0; }
    /** Inclusive endpoints in this window's grid coordinates, possibly outside the window. */
    default int selectionStartRow() { return 0; }
    default int selectionStartColumn() { return 0; }
    default int selectionEndRow() { return 0; }
    default int selectionEndColumn() { return 0; }
    /** First row in this window carrying the focused search match, or {@link Integer#MIN_VALUE} when none. */
    default int searchFocusRow() { return Integer.MIN_VALUE; }
    long binding();
    long textVersion();
    long screenEpoch();
    long inputGeneration();
    boolean alternate();
    int historyDepth();
    long historyShift();
    long historyGeneration();
    int columns();
    int terminalRows();
    int firstRow();
    int rowCount();
    float fraction();
    boolean reverse();
    int palette(int index);
    boolean cursorEnabled();
    int cursorShape();
    int cursorRow();
    int cursorColumn();
    boolean cursorVisible();
    Row row(int externalRow);

    /** End this draw's borrow, retaining any published baseline owned by the engine. */
    @Override void close();

    interface Row {
        char[] text();
        boolean wraps();
        boolean finalPad();
        int clusterEnd(int start);
        int clusterWidth(int start);

        /** Emit in grid order. Pass the same phase for both passes. When the cursor is
         * hidden, equivalent adjacent runs may merge across its column.
         * A background run may span several different graphics.
         * Ink is split at graphics, isolated symbols and non-grid advances. */
        void visitRuns(boolean backgrounds, boolean showCursor, Sink sink);
    }

    interface Sink {
        boolean gridAligned(char[] text, int start, int count, int width, int flags);
        void drawRun(Row row, Run run);
    }

    interface Run {
        int column();
        int columns();
        int start();
        int end();
        int flags();
        int foreground(boolean showCursor);
        int background(boolean showCursor);
        int underline();
        int underlineColor(boolean showCursor);
        int overlays();
        int searchColor();
        boolean cursor();
        int primitive();
        /** Scalar for a GLYPH run, zero otherwise. */
        default int glyphCodePoint() { return 0; }
        default int glyphColumns() { return 1; }
        /** Two independent single-column text clusters sharing only their ink. */
        default boolean flagPair() { return false; }
        boolean isolatedSymbol();
        /** Bits 0 and 1 authorize borrowing with cursor hidden and shown respectively. */
        int borrowMask();
    }
}
