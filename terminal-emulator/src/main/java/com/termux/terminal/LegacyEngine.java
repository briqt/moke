package com.termux.terminal;

import java.util.Properties;

// Remove with the legacy terminal engine.
/** Owns the Java emulator and all adapters that need its mutable buffer model. */
public final class LegacyEngine implements TerminalEngine {
    public static final Factory FACTORY = new Factory() {
        @Override public void setDefaultPalette(Properties colors) {
            TerminalColors.COLOR_SCHEME.updateWith(colors);
        }

        @Override public int encodeBeforeSize(int codePoint, boolean physical, boolean control,
                                              boolean alt, byte[] destination) {
            return encodeUnbound(codePoint, physical, control, alt, destination);
        }

        @Override public TerminalEngine create(TerminalOutput events, int columns, int rows, int width,
                                               int height, Integer transcriptRows, TerminalSessionClient client) {
            return new LegacyEngine(events, columns, rows, width, height, transcriptRows, client);
        }
    };

    private final TerminalEmulator terminal;
    private final LegacyDrawSource drawing = new LegacyDrawSource();
    private final LegacyScreen main;
    private LegacyScreen alternate;

    public LegacyEngine(TerminalOutput events, int columns, int rows, int cellWidth, int cellHeight,
                        Integer transcriptRows, TerminalSessionClient client) {
        this(new TerminalEmulator(events, columns, rows, cellWidth, cellHeight, transcriptRows, client));
    }

    public LegacyEngine(TerminalEmulator terminal) {
        this.terminal = terminal;
        main = new LegacyScreen(terminal.getScreen());
    }

    private static final class LegacyScreen implements Screen {
        final TerminalBuffer buffer;
        LegacyScreen(TerminalBuffer buffer) { this.buffer = buffer; }
        @Override public int getActiveRows() { return buffer.getActiveRows(); }
        @Override public int getActiveTranscriptRows() { return buffer.getActiveTranscriptRows(); }
        @Override public long getHistoryShift() { return buffer.getHistoryShift(); }
        @Override public long getHistoryGeneration() { return buffer.getHistoryGeneration(); }
        @Override public String getTranscriptText() { return buffer.getTranscriptText(); }
        @Override public boolean getLineWrap(int row) { return buffer.getLineWrap(row); }
    }

    @Override public Screen getScreen() {
        TerminalBuffer current = terminal.getScreen();
        if (current == main.buffer) return main;
        if (alternate == null || alternate.buffer != current) alternate = new LegacyScreen(current);
        return alternate;
    }

    @Override public int getColumns() { return terminal.mColumns; }
    @Override public int getRows() { return terminal.mRows; }
    @Override public void append(byte[] bytes, int length) { terminal.append(bytes, length); }
    @Override public void resize(int columns, int rows, int cellWidth, int cellHeight) {
        terminal.resize(columns, rows, cellWidth, cellHeight);
    }
    @Override public void reset() { terminal.reset(); }
    @Override public void resetPalette() { terminal.mColors.reset(); }
    @Override public void updateTerminalSessionClient(TerminalSessionClient client) {
        terminal.updateTerminalSessionClient(client);
    }
    @Override public void setMokeIgnoreAltScreen(boolean ignore) { terminal.setMokeIgnoreAltScreen(ignore); }
    @Override public void setResizeAnchor(int row, int column) { terminal.setResizeAnchor(row, column); }
    @Override public int[] takeResizeAnchor() { return terminal.takeResizeAnchor(); }
    @Override public long getScreenEpoch() { return terminal.getScreenEpoch(); }
    @Override public long getContentVersion() { return terminal.getContentVersion(); }
    @Override public long getInputModeGeneration() { return terminal.getInputModeGeneration(); }
    @Override public String getTitle() { return terminal.getTitle(); }
    @Override public boolean isAlternateBufferActive() { return terminal.isAlternateBufferActive(); }
    @Override public boolean isAutoScrollDisabled() { return terminal.isAutoScrollDisabled(); }
    @Override public void clearScrollCounter() { terminal.clearScrollCounter(); }
    @Override public int getCursorRow() { return terminal.getCursorRow(); }
    @Override public int getCursorCol() { return terminal.getCursorCol(); }
    @Override public boolean isCursorEnabled() { return terminal.isCursorEnabled(); }
    @Override public void setCursorStyle() { terminal.setCursorStyle(); }
    @Override public void setCursorBlinkingEnabled(boolean enabled) { terminal.setCursorBlinkingEnabled(enabled); }
    @Override public void setCursorBlinkState(boolean visible) { terminal.setCursorBlinkState(visible); }
    @Override public boolean isMouseTrackingActive() { return terminal.isMouseTrackingActive(); }
    @Override public boolean isBracketedPasteMode() { return terminal.isBracketedPasteMode(); }
    @Override public int scrollRoute(int mode) {
        return decideScroll(mode, isAlternateBufferActive(), isMouseTrackingActive());
    }

    /** Manual modes are an explicit, temporary request to send program input, in either buffer. */
    public static int decideScroll(int mode, boolean alternate, boolean mouseTracking) {
        if (mode == MODE_WHEEL) return ACTION_WHEEL;
        if (mode == MODE_ARROWS) return ACTION_ARROWS;
        if (mouseTracking) return ACTION_WHEEL;
        return alternate ? ACTION_ARROWS : ACTION_LOCAL;
    }

    @Override public int encodeCharacter(int codePoint, boolean physical, boolean controlDown,
                                         boolean altDown, byte[] destination) {
        return encodeUnbound(codePoint, physical, controlDown, altDown, destination);
    }

    static int encodeUnbound(int codePoint, boolean physical, boolean controlDown,
                             boolean prependEscape, byte[] destination) {
        if (controlDown) {
            if (codePoint >= 'a' && codePoint <= 'z') {
                codePoint = codePoint - 'a' + 1;
            } else if (codePoint >= 'A' && codePoint <= 'Z') {
                codePoint = codePoint - 'A' + 1;
            } else if (codePoint == ' ' || codePoint == '2') {
                codePoint = 0;
            } else if (codePoint == '[' || codePoint == '3') {
                codePoint = 27; // ^[ (Esc)
            } else if (codePoint == '\\' || codePoint == '4') {
                codePoint = 28;
            } else if (codePoint == ']' || codePoint == '5') {
                codePoint = 29;
            } else if (codePoint == '^' || codePoint == '6') {
                codePoint = 30; // control-^
            } else if (codePoint == '_' || codePoint == '7' || codePoint == '/') {
                // "Ctrl-/ sends 0x1f which is equivalent of Ctrl-_ since the days of VT102"
                // - http://apple.stackexchange.com/questions/24261/how-do-i-send-c-that-is-control-slash-to-the-terminal
                codePoint = 31;
            } else if (codePoint == '8') {
                codePoint = 127; // DEL
            }
        }

        // If not virtual or soft keyboard.
        if (physical) {
            // Work around bluetooth keyboards sending funny unicode characters instead
            // of the more normal ones from ASCII that terminal programs expect - the
            // desire to input the original characters should be low.
            switch (codePoint) {
                case 0x02DC: // SMALL TILDE.
                    codePoint = 0x007E; // TILDE (~).
                    break;
                case 0x02CB: // MODIFIER LETTER GRAVE ACCENT.
                    codePoint = 0x0060; // GRAVE ACCENT (`).
                    break;
                case 0x02C6: // MODIFIER LETTER CIRCUMFLEX ACCENT.
                    codePoint = 0x005E; // CIRCUMFLEX ACCENT (^).
                    break;
            }
        }

        if (codePoint > 1114111 || (codePoint >= 0xD800 && codePoint <= 0xDFFF)) {
            // 1114111 (= 2**16 + 1024**2 - 1) 是最大 code point，[0xD800,0xDFFF] 是代理区。
            throw new IllegalArgumentException("Invalid code point: " + codePoint);
        }

        int bufferPosition = 0;
        if (prependEscape) destination[bufferPosition++] = 27;

        if (codePoint <= /* 7 bits */0b1111111) {
            destination[bufferPosition++] = (byte) codePoint;
        } else if (codePoint <= /* 11 bits */0b11111111111) {
            /* 110xxxxx leading byte with leading 5 bits */
            destination[bufferPosition++] = (byte) (0b11000000 | (codePoint >> 6));
            /* 10xxxxxx continuation byte with following 6 bits */
            destination[bufferPosition++] = (byte) (0b10000000 | (codePoint & 0b111111));
        } else if (codePoint <= /* 16 bits */0b1111111111111111) {
            /* 1110xxxx leading byte with leading 4 bits */
            destination[bufferPosition++] = (byte) (0b11100000 | (codePoint >> 12));
            /* 10xxxxxx continuation byte with following 6 bits */
            destination[bufferPosition++] = (byte) (0b10000000 | ((codePoint >> 6) & 0b111111));
            /* 10xxxxxx continuation byte with following 6 bits */
            destination[bufferPosition++] = (byte) (0b10000000 | (codePoint & 0b111111));
        } else { /* 已确保 codePoint <= 1114111，最多 21 bits */
            /* 11110xxx leading byte with leading 3 bits */
            destination[bufferPosition++] = (byte) (0b11110000 | (codePoint >> 18));
            /* 10xxxxxx continuation byte with following 6 bits */
            destination[bufferPosition++] = (byte) (0b10000000 | ((codePoint >> 12) & 0b111111));
            /* 10xxxxxx continuation byte with following 6 bits */
            destination[bufferPosition++] = (byte) (0b10000000 | ((codePoint >> 6) & 0b111111));
            /* 10xxxxxx continuation byte with following 6 bits */
            destination[bufferPosition++] = (byte) (0b10000000 | (codePoint & 0b111111));
        }
        return bufferPosition;
    }

    @Override public String encodeKey(int keyCode, int modifiers) {
        return KeyHandler.getCode(keyCode, modifiers, terminal.isCursorKeysApplicationMode(),
            terminal.isKeypadApplicationMode());
    }
    @Override public String encodeExtraKey(ExtraKey key) {
        return key.encode(terminal.isCursorKeysApplicationMode());
    }
    @Override public byte[] encodeMouseEvent(int button, int x, int y, boolean pressed) {
        return terminal.encodeMouseEvent(button, x, y, pressed);
    }
    @Override public void sendMouseEvent(int button, int x, int y, boolean pressed) {
        terminal.sendMouseEvent(button, x, y, pressed);
    }
    @Override public String formatPaste(String text) { return terminal.formatPaste(text); }
    @Override public void paste(String text) { terminal.paste(text); }
    @Override public String getSelectedText(int x1, int y1, int x2, int y2) {
        return terminal.getSelectedText(x1, y1, x2, y2);
    }
    @Override public String visibleText(int firstRow) {
        return terminal.getScreen().getSelectedText(0, firstRow, getColumns(), firstRow + getRows());
    }

    public TerminalTextSnapshot textSnapshot(int col, int row) { return terminal.textSnapshot(col, row); }

    @Override public <T> T recognizeAt(int col, int row, Recognizer<T> recognizer) {
        TerminalTextSnapshot snapshot = textSnapshot(col, row);
        return snapshot == null ? null : recognizer.recognize(snapshot);
    }

    @Override public int[] wordAt(int row, int col) {
        int left = col, right = col;
        if (!" ".equals(getSelectedText(left, row, left, row))) {
            // Selecting something other than whitespace. Expand to word.
            while (left > 0 && !"".equals(getSelectedText(left - 1, row, left - 1, row))) {
                left--;
            }
            while (right < getColumns() - 1 && !"".equals(getSelectedText(right + 1, row, right + 1, row))) {
                right++;
            }
        }
        return new int[]{left, right};
    }

    @Override public int selectionColumn(int cy, int cx, boolean isStart) {
        int maxCol = getColumns() - 1;
        String line = getSelectedText(0, cy, cx, cy);
        if (line != null && !line.isEmpty()) {
            int col = 0;
            for (int i = 0, len = line.length(); i < len; i++) {
                char ch1 = line.charAt(i);
                if (ch1 == 0) {
                    break;
                }

                int wc;
                if (Character.isHighSurrogate(ch1) && i + 1 < len) {
                    char ch2 = line.charAt(++i);
                    wc = WcWidth.width(Character.toCodePoint(ch1, ch2));
                } else {
                    wc = WcWidth.width(ch1);
                }

                if (wc <= 0) {
                    continue;
                }

                final int cend = col + wc;
                if (isStart) {
                    if (cx == col) {
                        return col;
                    }
                    if (cx > col && cx < cend) {
                        return cend <= maxCol ? cend : col;
                    }
                } else if (cx >= col && cx < cend) {
                    return Math.min(maxCol, cend - 1);
                }
                col = cend;
            }
        }
        return cx;
    }

    @Override public Search search(String query) {
        return new Matches(getScreen(), TerminalBufferSearch.search(terminal.getScreen(), query));
    }

    private static final class Matches implements Search {
        final Screen screen;
        final TerminalBufferSearch.Result result;
        Matches(Screen screen, TerminalBufferSearch.Result result) {
            this.screen = screen;
            this.result = result;
        }
        @Override public Screen screen() { return screen; }
        @Override public long shift() { return result.historyShift; }
        @Override public long generation() { return result.historyGeneration; }
        @Override public int count() { return result.matches.length; }
        @Override public int firstRow(int i) { return result.matches[i].firstRow(); }
        @Override public int firstCol(int i) { return result.matches[i].firstCol(); }
        @Override public int lastRow(int i) { return result.matches[i].lastRow(); }

        @Override public int retainFocus(Search previous, int index) {
            if (index < 0 || index >= previous.count()) return count() - 1;
            if (previous.screen() == screen && previous.generation() == generation()) {
                long row = previous.firstRow(index) - (shift() - previous.shift());
                int col = previous.firstCol(index);
                for (int i = 0; i < count(); i++) {
                    if (firstRow(i) == row && firstCol(i) == col) return i;
                }
            }
            return Math.min(index, count() - 1);
        }

        @Override public int cellState(int focusedIndex, Screen currentBuffer, int externalRow, int column,
                                       long currentHistoryShift, long currentHistoryGeneration) {
            if (result.matches.length == 0 || currentHistoryGeneration != result.historyGeneration) {
                return Highlight.CELL_NONE;
            }
            if (currentBuffer != null && screen != currentBuffer) {
                return Highlight.CELL_NONE;
            }
            long delta = currentHistoryShift - result.historyShift;
            if (delta < Integer.MIN_VALUE / 2 || delta > Integer.MAX_VALUE / 2) {
                return Highlight.CELL_NONE;
            }
            int targetRow = externalRow + (int) delta;
            TerminalBufferSearch.Match[] matches = result.matches;

            // Binary search the first match whose lastRow >= targetRow.
            int lo = 0;
            int hi = matches.length - 1;
            int startIdx = matches.length;
            while (lo <= hi) {
                int mid = (lo + hi) >>> 1;
                if (matches[mid].lastRow() >= targetRow) {
                    startIdx = mid;
                    hi = mid - 1;
                } else {
                    lo = mid + 1;
                }
            }

            int state = Highlight.CELL_NONE;
            for (int i = startIdx; i < matches.length; i++) {
                TerminalBufferSearch.Match m = matches[i];
                if (m.firstRow() > targetRow) break;
                for (TerminalBufferSearch.Span span : m.spans) {
                    if (span.row == targetRow && column >= span.startCol && column < span.endCol) {
                        if (i == focusedIndex) return Highlight.CELL_FOCUSED;
                        state = Highlight.CELL_MATCH;
                    }
                }
            }
            return state;
        }
    }

    @Override public DrawSource frame(long binding, int top, float fraction, int y1, int y2, int x1, int x2,
                                      int[] selection, int[] tap, Highlight highlight) {
        return drawing.prepare(terminal, getScreen(), binding, top, fraction, y1, y2, x1, x2, selection, tap, highlight);
    }
    @Override public void publishFrame(DrawSource frame) {
        // The entire Java window is already available synchronously.
        if (frame != drawing) throw new IllegalArgumentException("Frame belongs to another engine");
    }
    @Override public void detachView(long binding) {
        if (drawing.binding() == binding) drawing.close();
    }
    @Override public void endOfInput() { /* History remains readable. */ }
    @Override public void close() { drawing.close(); }
}
