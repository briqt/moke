package com.termux.view;

import com.termux.terminal.TerminalEngine;

/** View-facing names for the temporary scroll mode and the frozen gesture route. */
public final class MokeScroll {
    private MokeScroll() {}

    public static final int MODE_SMART = TerminalEngine.MODE_SMART;
    public static final int MODE_WHEEL = TerminalEngine.MODE_WHEEL;
    public static final int MODE_ARROWS = TerminalEngine.MODE_ARROWS;
    public static final int ACTION_ARROWS = TerminalEngine.ACTION_ARROWS;
    public static final int ACTION_WHEEL = TerminalEngine.ACTION_WHEEL;
    public static final int ACTION_LOCAL = TerminalEngine.ACTION_LOCAL;
    public static final int ACTION_NONE = TerminalEngine.ACTION_NONE;
}
