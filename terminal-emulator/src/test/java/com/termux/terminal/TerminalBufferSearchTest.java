package com.termux.terminal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import org.junit.Test;

import java.nio.charset.StandardCharsets;

public class TerminalBufferSearchTest {

    private static TerminalEmulator newEmulator(int cols, int rows, int transcriptRows) {
        TerminalOutput sink = new TerminalOutput() {
            @Override public void write(byte[] data, int offset, int count) {}
            @Override public void titleChanged(String oldTitle, String newTitle) {}
            @Override public void onCopyTextToClipboard(String text) {}
            @Override public void onPasteTextFromClipboard() {}
            @Override public void onBell() {}
            @Override public void onColorsChanged() {}
            @Override public void onDirectoryChanged(String uri) {}
            @Override public void onNotification(String title, String body) {}
        };
        return new TerminalEmulator(sink, cols, rows, 0, 0, transcriptRows, null);
    }

    private static void feed(TerminalEmulator em, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        em.append(b, b.length);
    }

    @Test
    public void caseInsensitiveAndCjkWideCharColumnMapping() {
        TerminalEmulator em = newEmulator(40, 10, 100);
        // "ERR 墨客测试 Error" ->
        // E(0) R(1) R(2) ' '(3) 墨(4..6) 客(6..8) 测(8..10) 试(10..12) ' '(12) E(13)..r(17)
        feed(em, "ERR 墨客测试 Error\r\n");

        TerminalBufferSearch.Result cjkRes = TerminalBufferSearch.search(em.getScreen(), "客测");
        assertEquals(1, cjkRes.matches.length);
        assertEquals(1, cjkRes.matches[0].spans.length);
        assertEquals(0, cjkRes.matches[0].spans[0].row);
        assertEquals(6, cjkRes.matches[0].spans[0].startCol);
        assertEquals(10, cjkRes.matches[0].spans[0].endCol);

        TerminalBufferSearch.Result asciiRes = TerminalBufferSearch.search(em.getScreen(), "err");
        assertEquals(2, asciiRes.matches.length);
        assertEquals(0, asciiRes.matches[0].spans[0].startCol);
        assertEquals(3, asciiRes.matches[0].spans[0].endCol);
        assertEquals(13, asciiRes.matches[1].spans[0].startCol);
        assertEquals(16, asciiRes.matches[1].spans[0].endCol);
    }

    @Test
    public void softWrappedAsciiPathSplitsAcrossRows() {
        TerminalEmulator em = newEmulator(10, 6, 50);
        // "/var/log/n" (cols 0..10, row 0, soft-wrapped) + "ginx/err" (cols 0..8, row 1)
        feed(em, "/var/log/nginx/err\r\n");

        TerminalBufferSearch.Result res = TerminalBufferSearch.search(em.getScreen(), "NGINX");
        assertEquals(1, res.matches.length);
        TerminalBufferSearch.Match m = res.matches[0];
        assertEquals(2, m.spans.length);
        assertEquals(0, m.spans[0].row);
        assertEquals(9, m.spans[0].startCol);
        assertEquals(10, m.spans[0].endCol);
        assertEquals(1, m.spans[1].row);
        assertEquals(0, m.spans[1].startCol);
        assertEquals(4, m.spans[1].endCol);
    }

    @Test
    public void oddColumnTerminalWideCharWrapDoesNotInsertPhantomSpace() {
        // 5-column terminal: 2 CJK chars = 4 cols, 3rd CJK char wraps leaving col 4 unwritten.
        TerminalEmulator em = newEmulator(5, 6, 50);
        feed(em, "报错日志\r\n");

        TerminalBufferSearch.Result res = TerminalBufferSearch.search(em.getScreen(), "错日");
        assertEquals(1, res.matches.length);
        TerminalBufferSearch.Match m = res.matches[0];
        assertEquals(2, m.spans.length);
        assertEquals(0, m.spans[0].row);
        assertEquals(2, m.spans[0].startCol);
        assertEquals(4, m.spans[0].endCol);
        assertEquals(1, m.spans[1].row);
        assertEquals(0, m.spans[1].startCol);
        assertEquals(2, m.spans[1].endCol);

        // Explicit space at col 4 before a wide char MUST still be preserved!
        TerminalEmulator em2 = newEmulator(5, 6, 50);
        feed(em2, "abcd 日\r\n");
        TerminalBufferSearch.Result resSpace = TerminalBufferSearch.search(em2.getScreen(), "d 日");
        assertEquals(1, resSpace.matches.length);
        assertEquals(2, resSpace.matches[0].spans.length);

        // Reflow on resize (e.g. screen rotation 5 -> 10 cols) must NOT insert a phantom space!
        em.resize(10, 6, 0, 0);
        TerminalBufferSearch.Result resAfterResize = TerminalBufferSearch.search(em.getScreen(), "错日");
        assertEquals(1, resAfterResize.matches.length);
        assertEquals(1, resAfterResize.matches[0].spans.length);
        assertEquals(2, resAfterResize.matches[0].spans[0].startCol);
        assertEquals(6, resAfterResize.matches[0].spans[0].endCol);
    }

    @Test
    public void unicodeSpecialCaseFoldingAndRecycledRowClearLineWrap() {
        TerminalEmulator em = newEmulator(24, 4, 10);
        feed(em, "İSTANBUL ΟΔΥΣΣΕΥΣ straße\r\n");

        assertEquals(1, TerminalBufferSearch.search(em.getScreen(), "İSTANBUL").matches.length);
        assertEquals(1, TerminalBufferSearch.search(em.getScreen(), "i\u0307stanbul").matches.length);
        assertEquals(1, TerminalBufferSearch.search(em.getScreen(), "ΟΔΥΣΣΕΥΣ").matches.length);
        assertEquals(1, TerminalBufferSearch.search(em.getScreen(), "οδυσσευς").matches.length);
        assertEquals(1, TerminalBufferSearch.search(em.getScreen(), "straße").matches.length);

        // Ring-buffer row recycle after wrapping must clear mLineWrap on newly exposed blank rows!
        TerminalEmulator small = newEmulator(6, 3, 2);
        feed(small, "1234567890\r\n");
        for (int i = 0; i < 8; i++) {
            feed(small, "aa\r\n");
        }
        feed(small, "bb\r\n");
        // "aa" followed by "bb" on separate lines must NOT falsely stitch into "aa    bb" or "aabb"!
        assertEquals(0, TerminalBufferSearch.search(small.getScreen(), "aabb").matches.length);
        assertEquals(0, TerminalBufferSearch.search(small.getScreen(), "aa    bb").matches.length);
    }

    @Test
    public void scrollbackHistoryAndEmojiSurrogatePairs() {
        TerminalEmulator em = newEmulator(20, 4, 100);
        for (int i = 0; i < 12; i++) {
            feed(em, "line-" + i + (i == 2 ? " 🚀deploy" : "") + "\r\n");
        }
        assertTrue(em.getScreen().getActiveTranscriptRows() > 0);

        TerminalBufferSearch.Result res = TerminalBufferSearch.search(em.getScreen(), "🚀DEPLOY");
        assertEquals(1, res.matches.length);
        assertTrue("Match must be in negative scrollback rows", res.matches[0].firstRow() < 0);
        // "line-2 " is 7 cols, 🚀 is 2 cols (7..9), "deploy" is 6 cols (9..15)
        assertEquals(7, res.matches[0].spans[0].startCol);
        assertEquals(15, res.matches[0].spans[0].endCol);
    }
}
