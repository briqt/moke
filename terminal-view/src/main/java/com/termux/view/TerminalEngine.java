package com.termux.view;

/** What a {@link TerminalView} draws and sends input to: one screen, its history and its input modes, on the main thread. */
public interface TerminalEngine {
    /** Stable identity for one screen, including while the other screen is active. */
    interface Screen {
        int getActiveRows();
        int getActiveTranscriptRows();
        long getHistoryShift();
        long getHistoryGeneration();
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

    int MOUSE_LEFT_BUTTON = 0, MOUSE_LEFT_BUTTON_MOVED = 32;
    int KEYMOD_ALT = 0x80000000, KEYMOD_CTRL = 0x40000000, KEYMOD_SHIFT = 0x20000000, KEYMOD_NUM_LOCK = 0x10000000;

    enum Control { MODE, MOUSE_OFF, SAVE_MODE, RESTORE_MODE, SAVE_CURSOR, RESTORE_CURSOR, SCREEN, RESET }

    /** Whether the engine handles the key; if not, the view goes on to look for a character. */
    boolean sendKeyIntent(int keyCode, int modifiers);
    void sendScrollIntent(boolean arrows, int units, int x, int y, long gesture);
    void cancelScroll(long gesture);
    /** Where a scroll gesture goes: a {@link MokeScroll} action for a {@link MokeScroll} mode. */
    int route(int mode, boolean selecting, boolean running);
    void sendMouseEvent(int button, int x, int y, boolean pressed);

    /** Monotonic sequence of resize requests issued on this engine; 0 before any resize. */
    long getResizeSequence();
    /**
     * The history is read from this row on, until {@link #follow}. The engine keeps that text through other sizes, also
     * while the other screen is shown.
     */
    void readFrom(int row);
    /** Output is followed. */
    void follow();
    /**
     * The row now of the content at {@code position}: a row plus the shift it was counted with in an earlier
     * {@code generation} of the history. NaN if the engine does not know.
     */
    double rowNow(long generation, double position);

    int getColumns();
    int getRows();
    Screen getScreen();
    long getScreenEpoch();
    long getInputModeGeneration();
    boolean isAlternateBufferActive();
    int getCursorRow();
    boolean isCursorEnabled();
    void setCursorBlinkingEnabled(boolean enabled);
    void setCursorBlinkState(boolean visible);
    boolean isMouseTrackingActive();

    /** Whether {@link #search} has something new to report or to do. */
    boolean needsSearchRefresh();
    Search search(String query);
    void clearSearch();
    String visibleText(int firstRow);

    /** Shows the rows from top on, asking for a frame when they changed. */
    void viewport(long binding, int top, float fraction);
    /** As {@link #viewport}, for a gesture that may move on from there: the rows next to these are wanted too. */
    void scroll(long binding, int top, float fraction);
    /**
     * Shows the same rows and returns the newest complete frame, or null while there is none for this size. The
     * frame is drawn from those rows on as soon as it holds them.
     */
    DrawSource frame(long binding, int top, float fraction);
    /**
     * While {@link #frame} has none of this size: the newest one of another size, or null if it shows another screen
     * or one that was reset or cleared since. It is drawn in the grid it was made for, after {@link #fit}.
     */
    DrawSource earlierFrame(long binding);
    /** Sets such a frame to what a screen of so many of its rows shows of it: the rows read, or the last ones. */
    void fit(DrawSource frame, int rows);
    /** The frame was drawn. */
    void displayed(DrawSource frame);
    /** What is drawn is the screen in its present grid. Only then is a cell of the view the one a program has there. */
    boolean isGridDrawn();
    /** {@link #getDrawnRow} while nothing is drawn, or still the rows of a screen that was left. */
    int NOT_DRAWN = Integer.MIN_VALUE;
    /** The row drawn first: behind the viewport as long as its rows are not here. */
    int getDrawnRow();
    void detachView(long binding);
}
