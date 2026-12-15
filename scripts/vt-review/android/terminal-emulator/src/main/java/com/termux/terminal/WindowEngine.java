// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later
package com.termux.terminal;

/** Injected once, before the transport starts. All calls run on the session owner. */
public interface WindowEngine {
    interface Factory {
        TerminalEmulator create(TerminalSession session, TerminalSessionClient client,
                                int cols, int rows, int cellWidth, int cellHeight, int total);
    }
    void append(byte[] data, int length);
    void resize(int cols, int rows, int cellWidth, int cellHeight, int[] anchor);
    void primaryOnly(boolean enabled);
    void reset();
    void palette();
    void release();
    TerminalRow[] readRows(int first, int count);
    String select(int x1, int y1, int x2, int y2);
    TerminalBufferSearch.Match[] search(String query);
}
