package com.termux.view;

import static org.junit.Assert.assertEquals;

import com.termux.terminal.TerminalBufferSearch;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalOutput;

import org.junit.Test;

import java.nio.charset.StandardCharsets;

public class TerminalSearchHighlightTest {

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

    @Test
    public void cellStateTracksFocusedVsNormalAndLiveHistoryShift() {
        TerminalEmulator em = newEmulator(30, 4, 50);
        byte[] data = ("alpha hit\r\nbeta HIT\r\n").getBytes(StandardCharsets.UTF_8);
        em.append(data, data.length);

        TerminalBufferSearch.Result res = TerminalBufferSearch.search(em.getScreen(), "hit");
        assertEquals(2, res.matches.length);
        TerminalSearchHighlight hl = new TerminalSearchHighlight(res, 1);

        long shift0 = em.getScreen().getHistoryShift();
        long gen0 = em.getScreen().getHistoryGeneration();
        // Row 0 "alpha hit": cols 6..9 -> CELL_MATCH
        assertEquals(TerminalSearchHighlight.CELL_NONE, hl.cellState(0, 5, shift0, gen0));
        assertEquals(TerminalSearchHighlight.CELL_MATCH, hl.cellState(0, 6, shift0, gen0));
        assertEquals(TerminalSearchHighlight.CELL_MATCH, hl.cellState(0, 8, shift0, gen0));
        assertEquals(TerminalSearchHighlight.CELL_NONE, hl.cellState(0, 9, shift0, gen0));

        // Row 1 "beta HIT": cols 5..8 -> CELL_FOCUSED
        assertEquals(TerminalSearchHighlight.CELL_FOCUSED, hl.cellState(1, 5, shift0, gen0));
        assertEquals(TerminalSearchHighlight.CELL_FOCUSED, hl.cellState(1, 7, shift0, gen0));

        // Scroll 3 more lines so original rows 0 and 1 shift up by delta
        byte[] extra = ("one\r\ntwo\r\nthree\r\n").getBytes(StandardCharsets.UTF_8);
        em.append(extra, extra.length);
        long shift1 = em.getScreen().getHistoryShift();
        int delta = (int) (shift1 - shift0);
        assertEquals(TerminalSearchHighlight.CELL_MATCH, hl.cellState(0 - delta, 6, shift1, gen0));
        assertEquals(TerminalSearchHighlight.CELL_FOCUSED, hl.cellState(1 - delta, 5, shift1, gen0));

        // Generation mismatch invalidates stale coordinates cleanly
        assertEquals(TerminalSearchHighlight.CELL_NONE, hl.cellState(1 - delta, 5, shift1, gen0 + 1));

        // Switching to alternate screen buffer must not paint main-buffer highlights onto alt-screen!
        byte[] enterAlt = "\u001b[?1049h".getBytes(StandardCharsets.UTF_8);
        em.append(enterAlt, enterAlt.length);
        assertEquals(
            TerminalSearchHighlight.CELL_NONE,
            hl.cellState(
                em.getScreen(),
                1,
                5,
                em.getScreen().getHistoryShift(),
                em.getScreen().getHistoryGeneration()
            )
        );
    }
}
