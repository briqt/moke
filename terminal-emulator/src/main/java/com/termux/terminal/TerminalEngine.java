package com.termux.terminal;

/** One main-thread terminal per session. Feed delivers ordered effects synchronously via
 * the factory's TerminalOutput (including replies, title, clipboard, directory and bell).
 * Transport writes and their cancellation tokens stay with the session. */
public interface TerminalEngine {
    /** Creates a session on the first resize. */
    interface Factory {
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
        int focus();
        int step(boolean forward);
        /** Match [match] as found, unchanged by later results; null if there is none. */
        Object target(int match);
        /** {@link #row} of the target is on the screen shown now. */
        int PLACE = 0;
        /** The target was found on a screen not shown yet. */
        int WAIT = 1;
        /** The target's screen, history or binding has been replaced, or its row scrolled out. */
        int GONE = 2;
        int placement(Object target);
        /** The row of a target in {@link #PLACE}. */
        int row(Object target);
    }

    int MOUSE_LEFT_BUTTON = 0, MOUSE_LEFT_BUTTON_MOVED = 32, MOUSE_WHEELUP_BUTTON = 64, MOUSE_WHEELDOWN_BUTTON = 65;
    int KEYMOD_ALT = 0x80000000, KEYMOD_CTRL = 0x40000000, KEYMOD_SHIFT = 0x20000000, KEYMOD_NUM_LOCK = 0x10000000;
    int MODE_SMART = 0, MODE_WHEEL = 1, MODE_ARROWS = 2;
    int ACTION_ARROWS = 0, ACTION_WHEEL = 1, ACTION_LOCAL = 2, ACTION_NONE = 3;

    enum Control { MODE, SAVE_MODE, RESTORE_MODE, SAVE_CURSOR, RESTORE_CURSOR, SCREEN, RESET }
    default void displayed(DrawSource frame) {}
    default boolean sendKeyIntent(int keyCode, int modifiers) { return false; }
    default boolean sendScrollIntent(boolean arrows, int units, int x, int y, TerminalScrollToken token) { return false; }
    default void cancelScroll(TerminalScrollToken token) {}
    default void transportStarted() {}
    default void visibilityChanged() {}
    default void viewport(long binding, int top, float fraction) {}
    default boolean failed() { return false; }
    default boolean needsSearchRefresh() { return true; }
    default void clearSearch() {}
    default int route(int mode, boolean selecting, boolean running) {
        int action = selecting ? ACTION_LOCAL : scrollRoute(mode);
        return running || action == ACTION_LOCAL ? action : ACTION_NONE;
    }
    /** Drag from the current view selection, which may not have been drawn yet. Returns inclusive row/column pairs. */
    default int[] dragSelection(boolean startHandle, int row, int column,
                                int y1, int y2, int x1, int x2, int[] spans) { return null; }
    void resize(int columns, int rows, int cellWidth, int cellHeight);
    void reset();
    void resetPalette();
    void updateTerminalSessionClient(TerminalSessionClient client);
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
    byte[] encodeMouseEvent(int button, int x, int y, boolean pressed);
    void sendMouseEvent(int button, int x, int y, boolean pressed);
    void paste(String text);

    /** Inclusive selection endpoints. Spans are triples of row, start and inclusive end. */
    String getSelectedText(int x1, int y1, int x2, int y2);
    Search search(String query);
    String visibleText(int firstRow);

    /** Prepare the complete candidate, then acknowledge before exposing it to the renderer. */
    DrawSource frame(long binding, int top, float fraction, int y1, int y2, int x1, int x2,
                     int[] selection, int[] tap);
    void publishFrame(DrawSource frame);
    void detachView(long binding);
    void close();
}
