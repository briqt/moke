package com.termux.view;

import com.termux.terminal.LegacyDrawSource;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class TerminalSelectionSpansTest {

    @Test
    public void perRowSpansHighlightOnlyParticipatingCellsAndExcludePaddingAndOtherPanes() {
        // 56-column TUI padded URL: row 0 cols [10..52], row 1 cols [0..3].
        int[] spans = new int[]{0, 10, 52, 1, 0, 3};

        // Row 0: prefix [0..9] and right padding [53..55] must NOT be highlighted.
        for (int col = 0; col < 10; col++) {
            assertFalse("prefix col " + col, LegacyDrawSource.isCellSelected(0, col, 10, 55, spans));
        }
        for (int col = 10; col <= 52; col++) {
            assertTrue("url row0 col " + col, LegacyDrawSource.isCellSelected(0, col, 10, 55, spans));
        }
        for (int col = 53; col < 56; col++) {
            assertFalse("padding col " + col, LegacyDrawSource.isCellSelected(0, col, 10, 55, spans));
        }

        // Row 1: tail [0..3] highlighted; blanks [4..55] NOT highlighted.
        for (int col = 0; col <= 3; col++) {
            assertTrue("url row1 col " + col, LegacyDrawSource.isCellSelected(1, col, -1, 3, spans));
        }
        for (int col = 4; col < 56; col++) {
            assertFalse("after tail col " + col, LegacyDrawSource.isCellSelected(1, col, -1, 3, spans));
        }

        // Unrelated rows must not be highlighted even if free-selection bounds would span them.
        assertFalse(LegacyDrawSource.isCellSelected(2, 0, -1, 56, spans));
    }

    @Test
    public void candidateSwitchAndNegativeTranscriptRowsAndFreeSelectionFallbackWork() {
        // Switching to "First line only" leaves only row 0 highlighted.
        int[] firstRowOnly = new int[]{-4, 10, 52};
        assertTrue(LegacyDrawSource.isCellSelected(-4, 10, 10, 52, firstRowOnly));
        assertTrue(LegacyDrawSource.isCellSelected(-4, 52, 10, 52, firstRowOnly));
        assertFalse(LegacyDrawSource.isCellSelected(-4, 53, 10, 52, firstRowOnly));
        assertFalse(LegacyDrawSource.isCellSelected(-3, 0, -1, 3, firstRowOnly));

        // Null spans fall back to continuous free-selection range [sel1..sel2].
        assertFalse(LegacyDrawSource.isCellSelected(0, 4, 5, 12, null));
        assertTrue(LegacyDrawSource.isCellSelected(0, 5, 5, 12, null));
        assertTrue(LegacyDrawSource.isCellSelected(0, 12, 5, 12, null));
        assertFalse(LegacyDrawSource.isCellSelected(0, 13, 5, 12, null));
        assertFalse(LegacyDrawSource.isCellSelected(0, 0, -1, -1, null));
    }
}
