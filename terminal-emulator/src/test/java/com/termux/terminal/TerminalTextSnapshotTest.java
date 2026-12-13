package com.termux.terminal;

import java.util.Arrays;

public class TerminalTextSnapshotTest extends TerminalTestCase {
    public void testWrapPadAndWideCells() {
        withTerminalSized(13, 4).enterString("去 http://x/文件 OK");
        TerminalTextSnapshot s = mTerminal.textSnapshot(1, 1);
        assertEquals(2, s.rows.size());
        TerminalTextSnapshot.Row first = s.rows.get(0);
        assertEquals("去 http://x/", first.text);
        assertTrue(first.wrapsNext);
        byte[] layout = first.getLayout();
        assertEquals(0, layout[layout.length - 1]);
        assertEquals("文件 OK", s.rows.get(1).text.trim());
        assertEquals(2, s.rows.get(1).getLayout()[0]);
        assertEquals(TerminalTextSnapshot.Edge.START, s.left);
        assertEquals(TerminalTextSnapshot.Edge.MARGIN, s.right);
        enterString("\033[2J");
        assertEquals("去 http://x/", first.text);
        assertTrue(mTerminal.getContentVersion() > s.version);
    }

    public void testCombiningSurrogateAndHistory() {
        withTerminalSized(12, 3).enterString("e\u0301😀\r\ntwo\r\nthree\r\nfour");
        TerminalTextSnapshot s = mTerminal.textSnapshot(0, -1);
        assertEquals(-1, s.rows.get(0).row);
        assertTrue(Arrays.equals(new byte[]{1, 2, 2, 2}, Arrays.copyOf(s.rows.get(0).getLayout(), 4)));
        assertEquals(1, s.rows.size());
        long epoch = s.screenEpoch;
        enterString("\033[?1049h");
        assertTrue(mTerminal.textSnapshot(0, 0).alternate);
        enterString("\033[?1049l");
        assertTrue(mTerminal.getScreenEpoch() > epoch);
        resize(10, 3);
        assertTrue(mTerminal.getScreen().getHistoryGeneration() > s.generation);
    }

    public void testScrollRegionAndEvictionBoundaries() {
        withTerminalSized(16, 4).enterString("fixed\r\nfirst\r\nsecond\r\nlast");
        enterString("\033[2;3r\033[3;1H\n");
        assertEquals("fixed", mTerminal.textSnapshot(1, 0).rows.get(0).text.trim());
        assertEquals("second", mTerminal.textSnapshot(1, 1).rows.get(0).text.trim());
        assertEquals("last", mTerminal.textSnapshot(1, 3).rows.get(0).text.trim());
        enterString("\033[r\033[4;1H");
        enterString("\r\n".repeat(TerminalEmulator.DEFAULT_TERMINAL_TRANSCRIPT_ROWS + 1));
        int top = -mTerminal.getScreen().getActiveTranscriptRows();
        assertEquals(TerminalTextSnapshot.Edge.MARGIN, mTerminal.textSnapshot(0, top).left);
        assertNull(mTerminal.textSnapshot(0, top - 1));
    }

    public void testOversizeLogicalLineAndOverwrite() {
        withTerminalSized(80, 4);
        for (int i = 0; i < 80; i++) enterString("a".repeat(80));
        TerminalTextSnapshot s = mTerminal.textSnapshot(0, 0);
        assertEquals(TerminalTextSnapshot.Edge.CUT, s.left);
        int size = 0;
        for (TerminalTextSnapshot.Row row : s.rows) size += row.text.length();
        assertTrue(size <= 4097);
        enterString("\033[1;1Hz");
        assertEquals(s.shift, mTerminal.getScreen().getHistoryShift());
        assertTrue(mTerminal.getContentVersion() > s.version);
        mTerminal.reset();
        assertTrue(mTerminal.getScreen().getHistoryGeneration() > s.generation);
    }

    public void testGridHoldsCompleteRowsAroundTheTouch() {
        withTerminalSized(10, 4).enterString("0123456789\r\nabc\r\n去 http://x/");
        TerminalTextSnapshot s = mTerminal.textSnapshot(1, 1);
        assertEquals(4, s.grid.size());
        for (int i = 0; i < s.grid.size(); i++) {
            TerminalTextSnapshot.Row row = s.grid.get(i);
            assertEquals(i, row.row);
            assertEquals(0, row.startCol);
            int width = 0;
            byte[] layout = row.getLayout();
            for (int k = 0; k < layout.length; k += 2) width += layout[k];
            assertEquals(10, width);
        }
        assertEquals("0123456789", s.grid.get(0).text);
        assertFalse(s.grid.get(0).wrapsNext);
        assertTrue(s.grid.get(2).wrapsNext);
        enterString("\r\n".repeat(200));
        TerminalTextSnapshot far = mTerminal.textSnapshot(0, 3);
        assertEquals(81, far.grid.size());
        assertEquals(3, far.grid.get(far.grid.size() - 1).row);
    }
}
