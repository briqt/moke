package com.termux.terminal;

import static com.termux.terminal.TextStyle.*;

/** Two passes over borrowed Java rows. The row and run cursors are reused across draws. */
public final class LegacyDrawSource implements DrawSource, DrawSource.Row {
    private static final int SEARCH_MATCH_BG = 0x5CE8A92B;
    private static final int SEARCH_FOCUSED_BG = 0xFFE8A92B;
    private static final int SEARCH_FOCUSED_FG = 0xFF141516;
    private static final int BRIGHT = CHARACTER_ATTRIBUTE_BOLD | CHARACTER_ATTRIBUTE_BLINK;
    private static final int DECORATIONS = CHARACTER_ATTRIBUTE_UNDERLINE | CHARACTER_ATTRIBUTE_STRIKETHROUGH;

    private final Resolved run = new Resolved();
    private TerminalBuffer buffer;
    private TerminalEngine.Screen screen;
    private TerminalEngine.Highlight highlight;
    private TerminalRow line;
    private int[] palette, spans;
    private long binding, historyShift, historyGeneration, screenEpoch, textVersion, inputGeneration;
    private int historyDepth;
    private boolean alternate, cursorEnabled;
    private int columns, rows, first, count, cursorRow, cursorColumn, shape, y1, y2, x1, x2;
    private boolean visible, reverse, tap;
    private float fraction;
    private int external, sel1, sel2;

    LegacyDrawSource prepare(TerminalEmulator emulator, TerminalEngine.Screen screen, long binding,
                             int first, float fraction, int y1, int y2, int x1, int x2,
                             int[] selection, int[] taps, TerminalEngine.Highlight highlight) {
        this.binding = binding;
        this.screen = screen;
        buffer = emulator.getScreen();
        textVersion = emulator.getContentVersion();
        screenEpoch = emulator.getScreenEpoch();
        inputGeneration = emulator.getInputModeGeneration();
        alternate = emulator.isAlternateBufferActive();
        historyDepth = screen.getActiveTranscriptRows();
        historyShift = screen.getHistoryShift();
        historyGeneration = screen.getHistoryGeneration();
        palette = emulator.mColors.mCurrentColors;
        columns = emulator.mColumns;
        rows = emulator.mRows;
        this.first = first;
        this.fraction = fraction;
        count = Math.min(rows, first + rows + (fraction > 0 ? 1 : 0)) - first;
        cursorRow = emulator.getCursorRow();
        cursorColumn = emulator.getCursorCol();
        shape = emulator.getCursorStyle();
        cursorEnabled = emulator.isCursorEnabled();
        visible = emulator.shouldCursorBeVisible();
        reverse = emulator.isReverseVideo();
        this.y1 = y1;
        this.y2 = y2;
        this.x1 = x1;
        this.x2 = x2;
        tap = selection == null && taps != null;
        spans = tap ? taps : selection;
        this.highlight = highlight;
        return this;
    }

    @Override public void close() {
        line = null;
        spans = null;
        highlight = null;
        screen = null;
        buffer = null;
        palette = null;
    }

    @Override public long binding() { return binding; }
    @Override public long textVersion() { return textVersion; }
    @Override public long screenEpoch() { return screenEpoch; }
    @Override public long inputGeneration() { return inputGeneration; }
    @Override public boolean alternate() { return alternate; }
    @Override public int historyDepth() { return historyDepth; }
    @Override public long historyShift() { return historyShift; }
    @Override public long historyGeneration() { return historyGeneration; }
    @Override public boolean cursorEnabled() { return cursorEnabled; }
    @Override public int columns() { return columns; }
    @Override public int terminalRows() { return rows; }
    @Override public int firstRow() { return first; }
    @Override public int rowCount() { return count; }
    @Override public float fraction() { return fraction; }
    @Override public boolean reverse() { return reverse; }
    @Override public int palette(int index) { return palette[index]; }
    @Override public int cursorShape() { return shape; }
    @Override public int cursorRow() { return cursorRow; }
    @Override public int cursorColumn() { return cursorColumn; }
    @Override public boolean cursorVisible() { return visible; }

    @Override public Row row(int row) {
        external = row;
        line = buffer.allocateFullLineIfNecessary(buffer.externalToInternalRow(row));
        sel1 = sel2 = -1;
        if (row >= y1 && row <= y2) {
            if (row == y1) sel1 = x1;
            sel2 = row == y2 ? x2 : columns;
        }
        return this;
    }

    @Override public char[] text() { return line.mText; }
    @Override public boolean wraps() { return line.mLineWrap; }
    @Override public boolean finalPad() { return line.mLineWrap && line.mWideCharSkippedLastCol; }
    @Override public int clusterEnd(int start) { return clusterEnd(line.mText, start, line.getSpaceUsed()); }
    @Override public int clusterWidth(int start) {
        return Math.max(1, WcWidth.width(Character.codePointAt(line.mText, start, line.getSpaceUsed())));
    }

    private static int clusterEnd(char[] text, int index, int used) {
        int next = index + Character.charCount(Character.codePointAt(text, index, used));
        while (next < used && WcWidth.width(text, next) <= 0)
            next += Character.charCount(Character.codePointAt(text, next, used));
        return next;
    }

    public static boolean isCellSelected(int row, int col, int first, int last, int[] spans) {
        if (spans == null) return col >= first && col <= last;
        for (int i = 0; i + 2 < spans.length; i += 3) {
            if (spans[i] == row && col >= spans[i + 1] && col <= spans[i + 2]) return true;
        }
        return false;
    }

    private int search(int column) {
        return highlight == null ? TerminalEngine.Highlight.CELL_NONE
            : highlight.cellState(screen, external, column, historyShift, historyGeneration);
    }

    @Override public void visitRuns(boolean backgrounds, boolean showCursor, Sink sink) {
        char[] text = line.mText;
        int used = line.getSpaceUsed();
        // TerminalRow maintains this invariant across writes, copies, clears and reflow.
        // With only single-unit, single-column clusters both passes can index directly.
        boolean simple = !line.mHasNonOneWidthOrSurrogateChars;
        long[] styles = line.mStyle;
        int cursorX = external == cursorRow && showCursor ? cursorColumn : -1;
        long lastStyle = 0;
        boolean lastCursor = false, lastSelected = false, lastOwnRun = false, lastSymbol = false;
        int lastSearch = 0, lastGraphic = TEXT;
        int startColumn = 0, startIndex = 0;
        int column = 0, index = 0;
        while (column < columns && index < used) {
            int cp = simple ? text[index] : Character.codePointAt(text, index, used);
            int width = simple ? 1 : Math.max(1, WcWidth.width(cp));
            int next = simple ? index + 1 : clusterEnd(text, index, used);
            long style = styles[column];
            boolean cursor = cursorX == column || (width == 2 && cursorX == column + 1);
            boolean selected = isCellSelected(external, column, sel1, sel2, spans);
            int search = search(column);
            boolean symbol = false, ownRun = false;
            int graphic = TEXT;
            if (!backgrounds) {
                int primitive = cp < 0x2500 ? TEXT : LegacyGlyph.primitive(cp);
                if (next - index == Character.charCount(cp)) graphic = primitive;
                if (graphic == TEXT) {
                    symbol = width == 1 && cp >= 128 && primitive == TEXT && LegacyGlyph.isSymbol(cp);
                    ownRun = symbol || !sink.gridAligned(text, index, next - index, width, fontFlags(decodeEffect(style)));
                }
            }
            if (column != 0 && (style != lastStyle || cursor != lastCursor || selected != lastSelected
                || search != lastSearch || ownRun || lastOwnRun || graphic != lastGraphic)) {
                emit(sink, startColumn, column, startIndex, index, lastStyle, lastCursor,
                    lastSelected, lastSearch, lastGraphic, lastSymbol);
                startColumn = column;
                startIndex = index;
            }
            lastStyle = style;
            lastCursor = cursor;
            lastSelected = selected;
            lastSearch = search;
            lastOwnRun = ownRun;
            lastGraphic = graphic;
            lastSymbol = symbol;
            column += width;
            index = next;
        }
        if (column > startColumn)
            emit(sink, startColumn, column, startIndex, index, lastStyle, lastCursor,
                lastSelected, lastSearch, lastGraphic, lastSymbol);
    }

    private static int fontFlags(int effect) {
        return ((effect & BRIGHT) != 0 ? BOLD : 0) | ((effect & CHARACTER_ATTRIBUTE_ITALIC) != 0 ? ITALIC : 0);
    }

    private int color(int index, boolean bright) {
        if ((index & 0xff000000) == 0xff000000) return index;
        if (bright && index >= 0 && index < 8) index += 8;
        return palette[index];
    }

    private static int ink(int color, boolean focus, boolean selected, int effect) {
        if (focus) return selected ? color : SEARCH_FOCUSED_FG;
        if ((effect & CHARACTER_ATTRIBUTE_DIM) == 0) return color;
        int red = ((color >> 16) & 255) * 2 / 3;
        int green = ((color >> 8) & 255) * 2 / 3;
        int blue = (color & 255) * 2 / 3;
        return 0xff000000 | red << 16 | green << 8 | blue;
    }

    private void emit(Sink sink, int column, int limit, int start, int end, long style, boolean cursor,
                      boolean selected, int search, int graphic, boolean symbol) {
        run.column = column;
        run.columns = limit - column;
        run.start = start;
        run.end = end;
        run.cursor = cursor;
        run.graphic = graphic;
        run.symbol = symbol;
        int effect = decodeEffect(style);
        run.flags = fontFlags(effect)
            | ((effect & CHARACTER_ATTRIBUTE_STRIKETHROUGH) != 0 ? STRIKE : 0)
            | ((effect & CHARACTER_ATTRIBUTE_INVISIBLE) != 0 ? INVISIBLE : 0)
            | ((effect & CHARACTER_ATTRIBUTE_BLINK) != 0 ? BLINK : 0);
        run.underline = (effect & CHARACTER_ATTRIBUTE_UNDERLINE) != 0 ? 1 : 0;
        boolean focus = search == TerminalEngine.Highlight.CELL_FOCUSED;
        run.overlays = (selected ? (tap ? TAP : SELECTED) : 0) | (focus ? FOCUS : search != 0 ? MATCH : 0);
        run.searchColor = focus ? SEARCH_FOCUSED_BG : search != 0 ? SEARCH_MATCH_BG : 0;
        int fg = color(decodeForeColor(style), (effect & BRIGHT) != 0);
        int bg = color(decodeBackColor(style), false);
        boolean inverse = (effect & CHARACTER_ATTRIBUTE_INVERSE) != 0;
        boolean swap = (reverse || selected) ^ inverse;
        run.fore = ink(swap ? bg : fg, focus, selected, effect);
        run.back = swap ? fg : bg;
        boolean block = cursor && shape == BLOCK;
        run.cursorFore = block ? ink(inverse ? fg : bg, focus, true, effect) : run.fore;
        run.cursorBack = block ? (inverse ? bg : fg) : run.back;
        run.borrow = symbol ? borrowMask(column, end, style, effect, selected || search != 0) : 0;
        sink.drawRun(this, run);
    }

    private int borrowMask(int column, int next, long style, int effect, boolean covered) {
        int adjacent = column + 1;
        boolean blank = adjacent < columns && next < line.getSpaceUsed() && line.mText[next] == ' '
            && clusterEnd(next) == next + 1;
        if (!blank || covered) return 0;
        long neighbor = line.getStyle(adjacent);
        boolean compatible = style == neighbor;
        if (!compatible && ((effect | decodeEffect(neighbor)) & DECORATIONS) == 0) {
            int other = decodeEffect(neighbor);
            boolean swap = reverse ^ (other & CHARACTER_ATTRIBUTE_INVERSE) != 0;
            compatible = run.back == (swap ? color(decodeForeColor(neighbor), (other & BRIGHT) != 0)
                : color(decodeBackColor(neighbor), false));
        }
        boolean conflict = search(adjacent) != 0 || isCellSelected(external, adjacent, sel1, sel2, spans);
        if (!LegacyGlyph.canBorrow(true, 1, blank, compatible, false, conflict)) return 0;
        return cursorRow == external && (column == cursorColumn || adjacent == cursorColumn) ? 1 : 3;
    }

    private static final class Resolved implements Run {
        int column, columns, start, end, graphic, flags, overlays, underline, searchColor, borrow;
        int fore, back, cursorFore, cursorBack;
        boolean cursor, symbol;
        @Override public int column() { return column; }
        @Override public int columns() { return columns; }
        @Override public int start() { return start; }
        @Override public int end() { return end; }
        @Override public int flags() { return flags; }
        @Override public int foreground(boolean visible) { return visible ? cursorFore : fore; }
        @Override public int background(boolean visible) { return visible ? cursorBack : back; }
        @Override public int underline() { return underline; }
        @Override public int underlineColor(boolean visible) { return foreground(visible); }
        @Override public int overlays() { return overlays; }
        @Override public int searchColor() { return searchColor; }
        @Override public boolean cursor() { return cursor; }
        @Override public int primitive() { return graphic; }
        @Override public boolean isolatedSymbol() { return symbol; }
        @Override public int borrowMask() { return borrow; }
    }
}
