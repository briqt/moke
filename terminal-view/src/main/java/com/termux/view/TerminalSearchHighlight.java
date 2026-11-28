package com.termux.view;

import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalBufferSearch;

/**
 * Read-only highlight query snapshot consumed by {@link TerminalRenderer} without mutating
 * {@link com.termux.terminal.TerminalRow} style arrays.
 */
public final class TerminalSearchHighlight {

    public static final int CELL_NONE = 0;
    public static final int CELL_MATCH = 1;
    public static final int CELL_FOCUSED = 2;

    public final TerminalBufferSearch.Result result;
    public final int focusedIndex;

    public TerminalSearchHighlight(TerminalBufferSearch.Result result, int focusedIndex) {
        this.result = result;
        this.focusedIndex = focusedIndex;
    }

    public int cellState(int externalRow, int column, long currentHistoryShift, long currentHistoryGeneration) {
        return cellState(result != null ? result.buffer : null, externalRow, column, currentHistoryShift, currentHistoryGeneration);
    }

    /**
     * Returns {@link #CELL_NONE}, {@link #CELL_MATCH}, or {@link #CELL_FOCUSED} for {@code (externalRow, column)}
     * under {@code currentBuffer}'s {@code historyShift} and {@code historyGeneration}.
     */
    public int cellState(
        TerminalBuffer currentBuffer,
        int externalRow,
        int column,
        long currentHistoryShift,
        long currentHistoryGeneration
    ) {
        if (result == null || result.matches.length == 0 || currentHistoryGeneration != result.historyGeneration) {
            return CELL_NONE;
        }
        if (result.buffer != null && currentBuffer != null && result.buffer != currentBuffer) {
            return CELL_NONE;
        }
        long delta = currentHistoryShift - result.historyShift;
        if (delta < Integer.MIN_VALUE / 2 || delta > Integer.MAX_VALUE / 2) {
            return CELL_NONE;
        }
        int targetRow = externalRow + (int) delta;
        TerminalBufferSearch.Match[] matches = result.matches;

        // Binary search the first match whose lastRow >= targetRow.
        int lo = 0;
        int hi = matches.length - 1;
        int startIdx = matches.length;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (matches[mid].lastRow() >= targetRow) {
                startIdx = mid;
                hi = mid - 1;
            } else {
                lo = mid + 1;
            }
        }

        int state = CELL_NONE;
        for (int i = startIdx; i < matches.length; i++) {
            TerminalBufferSearch.Match m = matches[i];
            if (m.firstRow() > targetRow) break;
            for (TerminalBufferSearch.Span span : m.spans) {
                if (span.row == targetRow && column >= span.startCol && column < span.endCol) {
                    if (i == focusedIndex) return CELL_FOCUSED;
                    state = CELL_MATCH;
                }
            }
        }
        return state;
    }
}
