package com.termux.terminal;

import java.util.Properties;

/** One main-thread terminal per session. Feed delivers ordered effects synchronously via
 * the factory's TerminalOutput (including replies, title, clipboard, directory and bell).
 * Transport writes and their cancellation tokens stay with the session. */
public interface TerminalEngine {
    /** Chooses the engine before transport startup. Also owns defaults available before first size. */
    interface Factory {
        void setDefaultPalette(Properties colors);
        int encodeBeforeSize(int codePoint, boolean physical, boolean control, boolean alt, byte[] destination);
        TerminalEngine create(TerminalOutput events, int columns, int rows, int cellWidth, int cellHeight,
                              Integer transcriptRows, TerminalSessionClient client);
    }

    /** Stable identity for one screen, including while the other screen is active. */
    interface Screen {
        int getActiveRows();
        int getActiveTranscriptRows();
        long getHistoryShift();
        long getHistoryGeneration();
        String getTranscriptText();
        boolean getLineWrap(int row);
    }

    interface Search {
        Screen screen();
        long shift();
        long generation();
        int count();
        default boolean complete() { return true; }
        default int focus(int suggested) { return suggested; }
        default int step(boolean forward, int suggested) { return suggested; }
        int firstRow(int match);
        int lastRow(int match);
        int firstCol(int match);
        int retainFocus(Search previous, int index);
        int cellState(int focusedIndex, Screen current, int row, int col, long shift, long generation);
    }

    interface Highlight {
        int CELL_NONE = 0, CELL_MATCH = 1, CELL_FOCUSED = 2;
        int cellState(Screen screen, int row, int column, long shift, long generation);
    }

    // Host-specific capabilities and directory evidence stay in the app.
    interface Recognizer<T> { T recognize(TerminalTextSnapshot snapshot); }
    interface ExtraKey { String encode(boolean applicationCursor); }

    int MOUSE_LEFT_BUTTON = 0, MOUSE_LEFT_BUTTON_MOVED = 32, MOUSE_WHEELUP_BUTTON = 64, MOUSE_WHEELDOWN_BUTTON = 65;
    int KEYMOD_ALT = 0x80000000, KEYMOD_CTRL = 0x40000000, KEYMOD_SHIFT = 0x20000000, KEYMOD_NUM_LOCK = 0x10000000;
    int MODE_SMART = 0, MODE_WHEEL = 1, MODE_ARROWS = 2;
    int ACTION_ARROWS = 0, ACTION_WHEEL = 1, ACTION_LOCAL = 2, ACTION_NONE = 3;

    enum Control { MODE, SAVE_MODE, RESTORE_MODE, SAVE_CURSOR, RESTORE_CURSOR, SCREEN, RESET }
    default void transportStarted() {}
    default void visibilityChanged() {}
    default void viewport(long binding, int top, float fraction) {}
    default boolean failed() { return false; }
    default boolean nativeFrames() { return false; }
    default boolean needsSearchRefresh() { return true; }
    default void clearSearch() {}
    default int route(int mode, boolean selecting, boolean running) {
        int action = selecting ? ACTION_LOCAL : scrollRoute(mode);
        return running || action == ACTION_LOCAL ? action : ACTION_NONE;
    }
    /** Drag from the current view selection, which may not have been drawn yet. Returns inclusive row/column pairs. */
    default int[] dragSelection(boolean startHandle, int row, int column,
                                int y1, int y2, int x1, int x2, int[] spans) { return null; }
    void append(byte[] bytes, int length);
    void resize(int columns, int rows, int cellWidth, int cellHeight);
    void reset();
    void resetPalette();
    void updateTerminalSessionClient(TerminalSessionClient client);
    void setMokeIgnoreAltScreen(boolean ignore);
    void setResizeAnchor(int row, int column);
    int[] takeResizeAnchor();

    int getColumns();
    int getRows();
    Screen getScreen();
    long getScreenEpoch();
    long getContentVersion();
    long getInputModeGeneration();
    String getTitle();
    boolean isAlternateBufferActive();
    boolean isAutoScrollDisabled();
    void clearScrollCounter();
    int getCursorRow();
    int getCursorCol();
    boolean isCursorEnabled();
    void setCursorStyle();
    void setCursorBlinkingEnabled(boolean enabled);
    void setCursorBlinkState(boolean visible);

    boolean isMouseTrackingActive();
    boolean isBracketedPasteMode();
    int scrollRoute(int mode);
    /** Write one scalar and optional escape to a borrowed five-byte destination. */
    int encodeCharacter(int codePoint, boolean physical, boolean controlDown, boolean altDown, byte[] destination);
    String encodeKey(int keyCode, int modifiers);
    String encodeExtraKey(ExtraKey key);
    byte[] encodeMouseEvent(int button, int x, int y, boolean pressed);
    void sendMouseEvent(int button, int x, int y, boolean pressed);
    String formatPaste(String text);
    void paste(String text);

    /** Inclusive selection endpoints. Spans are triples of row, start and inclusive end. */
    int selectionColumn(int row, int col, boolean start);
    int[] wordAt(int row, int col);
    String getSelectedText(int x1, int y1, int x2, int y2);
    Search search(String query);
    <T> T recognizeAt(int col, int row, Recognizer<T> recognizer);
    String visibleText(int firstRow);

    /** Prepare the complete candidate, then acknowledge before exposing it to the renderer. */
    DrawSource frame(long binding, int top, float fraction, int y1, int y2, int x1, int x2,
                     int[] selection, int[] tap, Highlight highlight);
    void publishFrame(DrawSource frame);
    void detachView(long binding);
    void endOfInput();
    void close();
}
