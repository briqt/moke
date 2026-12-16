package com.termux.view;

import com.termux.terminal.TerminalEngine;

/** A search snapshot and the currently focused result. */
public final class TerminalSearchHighlight implements TerminalEngine.Highlight {
    public final TerminalEngine.Search result;
    public final int focusedIndex;

    public TerminalSearchHighlight(TerminalEngine.Search result, int focusedIndex) {
        this.result = result;
        this.focusedIndex = focusedIndex;
    }

    public int cellState(int row, int column, long shift, long generation) {
        return cellState(result.screen(), row, column, shift, generation);
    }

    @Override public int cellState(TerminalEngine.Screen screen, int row, int column, long shift, long generation) {
        return result.cellState(focusedIndex, screen, row, column, shift, generation);
    }
}
