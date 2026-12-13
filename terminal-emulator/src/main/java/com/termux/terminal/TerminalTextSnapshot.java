package com.termux.terminal;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** A bounded copy of the logical line around a touch in external grid coordinates. */
public final class TerminalTextSnapshot {
    private static final int SIDE_LIMIT = 2048;
    private static final int SIDE_ROWS = 128;
    private static final int WORK_LIMIT = 32768;
    /** Complete rows around the touch for continuing an address over rows without a wrap marker. */
    private static final int GRID_SIDE_ROWS = 80;
    private static final int GRID_WORK_LIMIT = 65536;

    public enum Edge { START, SEPARATED, MARGIN, CUT }

    public static final class Row {
        public final int row, startCol;
        public final boolean wrapsNext;
        public final String text;
        private final byte[] layout;

        private Row(int row, int startCol, boolean wrapsNext, String text, byte[] layout) {
            this.row = row;
            this.startCol = startCol;
            this.wrapsNext = wrapsNext;
            this.text = text;
            this.layout = layout;
        }

        /** Each pair contains the width in grid columns and the length in UTF-16 units. */
        public byte[] getLayout() { return layout.clone(); }
    }

    public final List<Row> rows;
    /** Consecutive complete rows (all columns, from column 0) around the touch row. */
    public final List<Row> grid;
    public final int columns, touchRow, touchCol;
    public final boolean alternate;
    public final long screenEpoch, generation, shift, version;
    public final Edge left, right;

    private TerminalTextSnapshot(Reader reader, List<Row> rows, List<Row> grid, int row, int col, Edge left, Edge right) {
        TerminalEmulator emulator = reader.emulator;
        this.rows = Collections.unmodifiableList(rows);
        this.grid = Collections.unmodifiableList(grid);
        this.columns = emulator.mColumns;
        touchRow = row;
        touchCol = col;
        alternate = emulator.isAlternateBufferActive();
        screenEpoch = emulator.getScreenEpoch();
        generation = reader.buffer.getHistoryGeneration();
        shift = reader.buffer.getHistoryShift();
        version = emulator.getContentVersion();
        this.left = left;
        this.right = right;
    }

    static TerminalTextSnapshot capture(TerminalEmulator emulator, int col, int row) {
        Reader reader = new Reader(emulator);
        if (col < 0 || col >= emulator.mColumns || row < reader.top || row >= emulator.mRows) return null;
        Line center = reader.read(row);
        if (center == null) return null;
        int index = 0;
        while (center.cols[index + 1] <= col) index++;
        Side left = new Side(), right = new Side();
        int start = left.take(center, index, -1);
        int end = right.take(center, index + 1, 1);
        List<Row> rows = new ArrayList<>();
        Edge leftEdge = reader.extend(center, start, -1, left, rows);
        Collections.reverse(rows);
        rows.add(center.slice(start, end));
        Edge rightEdge = reader.extend(center, end, 1, right, rows);
        return new TerminalTextSnapshot(reader, rows, grid(emulator, row), row, col, leftEdge, rightEdge);
    }

    private static List<Row> grid(TerminalEmulator emulator, int row) {
        Reader reader = new Reader(emulator);
        reader.work = GRID_WORK_LIMIT;
        List<Row> above = new ArrayList<>(), below = new ArrayList<>();
        for (int r = row; r >= Math.max(reader.top, row - GRID_SIDE_ROWS); r--) {
            Line line = reader.read(r);
            if (line == null) break;
            above.add(line.slice(0, line.count));
        }
        for (int r = row + 1; r < Math.min(emulator.mRows, row + GRID_SIDE_ROWS + 1) && !above.isEmpty(); r++) {
            Line line = reader.read(r);
            if (line == null) break;
            below.add(line.slice(0, line.count));
        }
        Collections.reverse(above);
        above.addAll(below);
        return above;
    }

    private static final class Side {
        int cols = SIDE_LIMIT, chars = SIDE_LIMIT;

        int take(Line line, int index, int direction) {
            while (direction < 0 ? index > 0 : index < line.count) {
                int next = index + direction;
                int width = Math.abs(line.cols[next] - line.cols[index]);
                int length = Math.abs(line.offsets[next] - line.offsets[index]);
                if (width > cols || length > chars) break;
                cols -= width;
                chars -= length;
                index = next;
            }
            return index;
        }
    }

    private static final class Line {
        final int row;
        final boolean wrap;
        final char[] text;
        final int[] cols, offsets;
        int count;

        Line(int row, boolean wrap, char[] text, int columns) {
            this.row = row;
            this.wrap = wrap;
            this.text = text;
            cols = new int[columns + 1];
            offsets = new int[columns + 1];
        }

        Row slice(int start, int end) {
            byte[] layout = new byte[(end - start) * 2];
            for (int i = start; i < end; i++) {
                layout[2 * (i - start)] = (byte) (cols[i + 1] - cols[i]);
                layout[2 * (i - start) + 1] = (byte) (offsets[i + 1] - offsets[i]);
            }
            return new Row(row, cols[start], wrap, new String(text, offsets[start], offsets[end] - offsets[start]), layout);
        }
    }

    private static final class Reader {
        final TerminalEmulator emulator;
        final TerminalBuffer buffer;
        final int top;
        int work = WORK_LIMIT;

        Reader(TerminalEmulator emulator) {
            this.emulator = emulator;
            buffer = emulator.getScreen();
            top = -buffer.getActiveTranscriptRows();
        }

        TerminalRow slot(int row) { return buffer.mLines[buffer.externalToInternalRow(row)]; }

        Line read(int row) {
            TerminalRow source = slot(row);
            int cols = emulator.mColumns;
            int used = source == null ? cols : source.getSpaceUsed();
            int cost = Math.max(cols, used);
            if (used < 0 || cost > work) return null;
            work -= cost;
            char[] text;
            if (source == null) {
                text = new char[cols];
                Arrays.fill(text, ' ');
            } else {
                text = source.mText;
            }
            boolean wrap = source != null && source.mLineWrap;
            int actualCols = cols - (wrap && source.mWideCharSkippedLastCol ? 1 : 0);
            Line line = new Line(row, wrap, text, cols);
            int col = 0, offset = 0;
            while (col < actualCols && offset < used) {
                int cp = Character.codePointAt(text, offset, used);
                int width = WcWidth.width(cp);
                if (width < 1 || width > 2 || col + width > actualCols) return null;
                int next = offset + Character.charCount(cp);
                while (next < used) {
                    int suffix = Character.codePointAt(text, next, used);
                    if (WcWidth.width(suffix) > 0) break;
                    next += Character.charCount(suffix);
                }
                if (next - offset > 255) return null;
                col += width;
                offset = next;
                line.cols[++line.count] = col;
                line.offsets[line.count] = offset;
            }
            if (col != actualCols) return null;
            if (actualCols < cols) {
                line.cols[++line.count] = cols;
                line.offsets[line.count] = offset;
            }
            return line;
        }

        Edge extend(Line line, int index, int direction, Side side, List<Row> rows) {
            for (int visited = 1; ; visited++) {
                if (index != (direction < 0 ? 0 : line.count)) return Edge.CUT;
                int nextRow = line.row + direction;
                if (direction < 0) {
                    if (nextRow < top) {
                        // While every forward shift still has a retained row, the initial edge survives.
                        return buffer.getHistoryShift() == buffer.getActiveTranscriptRows() ? Edge.START : Edge.MARGIN;
                    }
                    TerminalRow previous = slot(nextRow);
                    if (previous == null) return Edge.SEPARATED;
                    if (!previous.mLineWrap) {
                        int n = previous.getSpaceUsed();
                        return n > 0 && previous.mText[n - 1] == ' ' ? Edge.SEPARATED : Edge.MARGIN;
                    }
                } else {
                    if (!line.wrap) return Edge.MARGIN;
                    if (nextRow >= emulator.mRows || slot(nextRow) == null) return Edge.CUT;
                }
                if (visited >= SIDE_ROWS || side.cols == 0 || side.chars == 0) return Edge.CUT;
                line = read(nextRow);
                if (line == null) return Edge.CUT;
                int from = direction < 0 ? line.count : 0;
                index = side.take(line, from, direction);
                if (from == index) return Edge.CUT;
                rows.add(line.slice(Math.min(from, index), Math.max(from, index)));
            }
        }
    }
}
