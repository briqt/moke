package com.termux.terminal;

import java.nio.charset.StandardCharsets;

/** A client which receives callbacks from events triggered by feeding input to a {@link TerminalEngine}. */
public abstract class TerminalOutput {

    /** Write a string using the UTF-8 encoding to the terminal client. */
    public final void write(String data) {
        if (data == null) return;
        byte[] bytes = data.getBytes(StandardCharsets.UTF_8);
        write(bytes, 0, bytes.length);
    }

    /** Write bytes to the terminal client. */
    public abstract void write(byte[] data, int offset, int count);

    /** Notify the terminal client that the terminal title has changed. */
    public abstract void titleChanged(String oldTitle, String newTitle);

    /** Notify the terminal client that text should be copied to clipboard. */
    public abstract void onCopyTextToClipboard(String text);

    /** [moke] A remote program asked to write [text] to the clipboard (OSC 52); the client applies its own policy. */
    public void onRemoteCopyTextToClipboard(String text) {}

    /** Notify the terminal client that text should be pasted from clipboard. */
    public abstract void onPasteTextFromClipboard();

    /** Notify the terminal client that a bell character (ASCII 7, bell, BEL, \a, ^G)) has been received. */
    public abstract void onBell();

    public abstract void onColorsChanged();

    /**
     * [moke] The remote program asked for a desktop notification (OSC 9 / OSC 777).
     * Non-abstract so existing implementations need not care; [title] may be null.
     */
    public void onNotification(String title, String body) {
    }

    /** [moke] A complete OSC 7 frame reported a raw directory URI; the client validates it. */
    public void onDirectoryAt(String uri, int row, int column, boolean alternate,
                              long epoch, long generation, long shift) {
        onDirectoryChanged(uri);
    }

    public void onControl(TerminalEngine.Control control, int id, boolean enabled) {}
    public void onEngineFailure() {}

    public void onDirectoryChanged(String uri) {
    }

}
