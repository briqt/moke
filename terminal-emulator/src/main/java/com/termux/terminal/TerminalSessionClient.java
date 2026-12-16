package com.termux.terminal;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * The interface for communication between {@link TerminalSession} and its client. It is used to
 * send callbacks to the client when {@link TerminalSession} changes or for sending other
 * back data to the client like logs.
 */
public interface TerminalSessionClient {

    default String engineSessionId() { return null; }
    default void observeTerminalVisibility(Runnable callback) {}
    default String activeTerminalId() { return null; }
    default boolean terminalVisible() { return false; }
    default void onEngineFailure(TerminalSession session) {}
    default void onControl(TerminalSession session, TerminalEngine.Control control, int id, boolean enabled) {}
    default void onDirectoryAt(TerminalSession session, String uri, int row, int column, boolean alternate,
                               long epoch, long generation, long shift) {
        onDirectoryChanged(session, uri);
    }

    void onTextChanged(@NonNull TerminalSession changedSession);

    void onTitleChanged(@NonNull TerminalSession changedSession);

    void onSessionFinished(@NonNull TerminalSession finishedSession);

    void onCopyTextToClipboard(@NonNull TerminalSession session, String text);

    /** [moke] Remote clipboard write (OSC 52). Ignored unless the client opts in. */
    default void onRemoteCopyTextToClipboard(@NonNull TerminalSession session, String text) {}

    void onPasteTextFromClipboard(@Nullable TerminalSession session);

    void onBell(@NonNull TerminalSession session);

    void onColorsChanged(@NonNull TerminalSession session);

    void onTerminalCursorStateChange(boolean state);

    void setTerminalShellPid(@NonNull TerminalSession session, int pid);



    Integer getTerminalCursorStyle();



    void logError(String tag, String message);

    void logWarn(String tag, String message);

    void logInfo(String tag, String message);

    void logDebug(String tag, String message);

    void logVerbose(String tag, String message);

    void logStackTraceWithMessage(String tag, String message, Exception e);

    void logStackTrace(String tag, Exception e);


    /** [moke] Remote program requested a desktop notification (OSC 9 / OSC 777). [title] may be null. */
    default void onNotification(@NonNull TerminalSession session, String title, String body) {
    }

    /** [moke] A complete OSC 7 frame reported a raw directory URI; the client validates it. */
    default void onDirectoryChanged(@NonNull TerminalSession session, @NonNull String uri) {
    }
}
