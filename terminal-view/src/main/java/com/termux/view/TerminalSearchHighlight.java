package com.termux.view;

import com.termux.terminal.TerminalEngine;

/** A search snapshot and the currently focused result. */
public final class TerminalSearchHighlight {
    public final TerminalEngine.Search result;
    public final int focusedIndex;

    public TerminalSearchHighlight(TerminalEngine.Search result, int focusedIndex) {
        this.result = result;
        this.focusedIndex = focusedIndex;
    }
}
