package com.termux.view;

import com.termux.terminal.TerminalEngine;

/** The terminal a {@link TerminalView} shows. Its host implements this; the view calls it on the main thread. */
public interface TerminalSession {
    /** The engine to draw and to send input to, or null before the first size and once the host disposed of it. */
    TerminalEngine getEmulator();

    /** Whether the terminal still takes input. The screen of one that ended can still be read. */
    boolean isRunning();

    /** The first size opens the terminal; every later one resizes it. */
    void updateSize(int columns, int rows, int cellWidthPixels, int cellHeightPixels);

    /** Sends text as it is, without the handling a paste gets. */
    void write(String text);

    /** Sends one typed character, encoded for the terminal's current modes. */
    void writeCharacter(int codePoint, boolean physical, boolean controlDown, boolean altDown);

    /** The user asked to paste the clipboard. */
    void onPasteTextFromClipboard();
}
