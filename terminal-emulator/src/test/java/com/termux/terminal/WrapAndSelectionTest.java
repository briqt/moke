package com.termux.terminal;

public class WrapAndSelectionTest extends TerminalTestCase {

    public void testWideCharDeadCellSelectionAndJoinModes() {
        withTerminalSized(5, 4).enterString("abcd中");
        assertTrue(mTerminal.getScreen().getLineWrap(0));
        assertTrue(mTerminal.getScreen().hasWideCharSkippedLastCol(0));

        assertEquals("abcd中", mTerminal.getScreen().getSelectedText(0, 0, 4, 1, true, false));
        assertEquals("abcd中", mTerminal.getScreen().getSelectedText(0, 0, 4, 1, true, true));
        assertEquals("abcd\n中", mTerminal.getScreen().getSelectedText(0, 0, 4, 1, false, false));
        assertEquals("abcd中", mTerminal.getScreen().getSelectedText(0, 0, 4, 1, false, true));

        // Selecting only the dead cell returns empty string; starting on the dead cell copies next row cleanly.
        assertEquals("", mTerminal.getSelectedText(4, 0, 4, 0));
        assertEquals("中", mTerminal.getSelectedText(4, 0, 1, 1));

        // Multi-row CJK wrap copies with zero phantom spaces.
        withTerminalSized(5, 4).enterString("一二三四五六");
        assertEquals("一二三四五六", mTerminal.getScreen().getTranscriptText());

        // Real trailing space before a dead cell is preserved.
        withTerminalSized(5, 4).enterString("abc 中");
        assertTrue(mTerminal.getScreen().hasWideCharSkippedLastCol(0));
        assertEquals("abc 中", mTerminal.getSelectedText(0, 0, 4, 1));
        assertEquals(" ", mTerminal.getSelectedText(3, 0, 3, 0));
        assertEquals("", mTerminal.getSelectedText(4, 0, 4, 0));
    }

    public void testLastColExistingContentNotMarkedAsDeadCell() {
        // Existing width-1 glyph in last column must not be dropped when wide char wraps from last column.
        withTerminalSized(5, 3).enterString("abcdX\033[1;5H中");
        assertTrue(mTerminal.getScreen().getLineWrap(0));
        assertFalse(mTerminal.getScreen().hasWideCharSkippedLastCol(0));
        assertEquals("abcdX中", mTerminal.getSelectedText(0, 0, 4, 1));
        TerminalTextSnapshot snap1 = mTerminal.textSnapshot(0, 0);
        assertNotNull(snap1);
        assertEquals("abcdX", snap1.rows.get(0).text);

        // Existing width-2 glyph occupying cols 3..4 must not be marked as dead cell or break snapshot invariants.
        withTerminalSized(5, 3).enterString("abc中\033[1;5H文");
        assertTrue(mTerminal.getScreen().getLineWrap(0));
        assertFalse(mTerminal.getScreen().hasWideCharSkippedLastCol(0));
        assertEquals("abc中文", mTerminal.getSelectedText(0, 0, 4, 1));
        TerminalTextSnapshot snap2 = mTerminal.textSnapshot(0, 0);
        assertNotNull(snap2);
        assertEquals("abc中", snap2.rows.get(0).text);

        // Space carrying a combining mark in last column must not be treated as a dead cell.
        withTerminalSized(5, 3).enterString("abcd \u0301\033[1;5H中");
        assertTrue(mTerminal.getScreen().getLineWrap(0));
        assertFalse(mTerminal.getScreen().hasWideCharSkippedLastCol(0));
        assertEquals("abcd \u0301中", mTerminal.getSelectedText(0, 0, 4, 1));
    }

    public void testDeccraAndIchDoNotCorruptLineWrap() {
        // DECCRA rectangular copy takes on destination line attributes, never inheriting source mLineWrap.
        withTerminalSized(5, 4).enterString("abcdef\033[4;1HZ\033[1;1;1;5;1;3;1$v");
        assertTrue(mTerminal.getScreen().getLineWrap(0));
        assertFalse(mTerminal.getScreen().getLineWrap(2));
        assertEquals("abcdef\nabcde\nZ", mTerminal.getScreen().getTranscriptText());

        // ICH shifting characters right on an already-wrapped row keeps its line wrap intact.
        withTerminalSized(5, 3).enterString("abcdef\033[1;2H\033[@");
        assertTrue(mTerminal.getScreen().getLineWrap(0));
        assertEquals("a bcdf", mTerminal.getSelectedText(0, 0, 4, 1));
    }

    public void testVerticalRowMovesPreserveInternalWrapsAndBreakBoundaries() {
        // IL preserves wrap inside moved block (including dead-cell flag).
        withTerminalSized(5, 4).enterString("abcd中\033[1;1H\033[L");
        assertFalse(mTerminal.getScreen().getLineWrap(0));
        assertTrue(mTerminal.getScreen().getLineWrap(1));
        assertTrue(mTerminal.getScreen().hasWideCharSkippedLastCol(1));
        assertEquals("abcd中", mTerminal.getSelectedText(0, 1, 4, 2));

        // IL in the middle of a wrapped pair breaks the stationary top row's wrap.
        withTerminalSized(5, 4).enterString("abcdef\033[2;1H\033[LZ");
        assertFalse(mTerminal.getScreen().getLineWrap(0));
        assertEquals("abcde\nZ\nf", mTerminal.getScreen().getTranscriptText());

        // IL truncating bottom of scroll region clears wrap on the newly last row of the region.
        withTerminalSized(5, 4).enterString("abcdef\033[3;1Hq\033[1;2r\033[1;1H\033[L");
        assertFalse(mTerminal.getScreen().getLineWrap(1));
        assertEquals("abcde\nq", mTerminal.getScreen().getTranscriptText());

        // IL at row 0 breaks transcript row -1 wrap.
        withTerminalSized(5, 2).enterString("abcdefghijk");
        assertTrue(mTerminal.getScreen().getLineWrap(-1));
        enterString("\033[1;1H\033[LZ");
        assertFalse(mTerminal.getScreen().getLineWrap(-1));
        assertEquals("abcde\nZ\nfghij", mTerminal.getScreen().getTranscriptText());

        // DL preserves internal wrap when moving block up, and clears boundaries.
        withTerminalSized(5, 4).enterString("top\r\nabcd中\033[1;1H\033[M");
        assertTrue(mTerminal.getScreen().getLineWrap(0));
        assertTrue(mTerminal.getScreen().hasWideCharSkippedLastCol(0));
        assertEquals("abcd中", mTerminal.getSelectedText(0, 0, 4, 1));

        withTerminalSized(5, 4).enterString("abcdef\r\nZ\033[2;1H\033[M");
        assertFalse(mTerminal.getScreen().getLineWrap(0));
        assertEquals("abcde\nZ", mTerminal.getScreen().getTranscriptText());

        // Full-region DL clears all wraps cleanly.
        withTerminalSized(5, 3).enterString("abcdefghij\033[1;1H\033[5M");
        assertLineWraps(false, false, false);

        // SD & RI preserve internal wraps and break top/bottom region boundaries.
        withTerminalSized(5, 4).enterString("abcd中\033[1;1H\033[T");
        assertTrue(mTerminal.getScreen().getLineWrap(1));
        assertTrue(mTerminal.getScreen().hasWideCharSkippedLastCol(1));
        assertEquals("abcd中", mTerminal.getSelectedText(0, 1, 4, 2));

        withTerminalSized(5, 3).enterString("abcdeF\033[3;1Hq\033[1;2r\033[1;1H\033[T");
        assertFalse(mTerminal.getScreen().getLineWrap(1));
        assertEquals("abcde\nq", mTerminal.getScreen().getTranscriptText());

        withTerminalSized(5, 3).enterString("abcdeF\033[3;1Hq\033[1;2r\033[1;1H\033M");
        assertFalse(mTerminal.getScreen().getLineWrap(1));
        assertEquals("abcde\nq", mTerminal.getScreen().getTranscriptText());

        // SU / scrollDownOneLine with topMargin > 0 breaks fixed header wrap and scrolled-off top row wrap.
        withTerminalSized(5, 4).enterString("abcdefghijkl\033[2;3r\033[3;1H\033[S");
        assertFalse(mTerminal.getScreen().getLineWrap(0));
        assertFalse(mTerminal.getScreen().getLineWrap(-1));
        assertFalse(mTerminal.getScreen().getLineWrap(1));

        // Zero-height moveRows is a safe no-op.
        mTerminal.getScreen().moveRows(0, 0, 2);
    }

    public void testRowCopyFromCombiningMarksAndWideCharStyles() {
        // Overwriting a row that had combining marks with a wide-char dead-cell row leaves zero stale marks.
        withTerminalSized(5, 3).enterString("aB\u0301cdX\r\n中中中");
        assertTrue(mTerminal.getScreen().hasWideCharSkippedLastCol(1));
        // Differentiate second-column style of the first wide char on row 1 via DECCARA bold on col 2 (1-based).
        enterString("\033[2;2;2;2;1$r");
        long expectedSecondColStyle = getStyleAt(1, 1);
        assertTrue((TextStyle.decodeEffect(expectedSecondColStyle) & TextStyle.CHARACTER_ATTRIBUTE_BOLD) != 0);

        enterString("\033[1;1H\033[M");
        assertEquals("中中中", mTerminal.getSelectedText(0, 0, 4, 1));
        assertTrue(mTerminal.getScreen().hasWideCharSkippedLastCol(0));
        assertEquals(expectedSecondColStyle, getStyleAt(0, 1));
    }

    public void testGetWordAtLocationWithDeadCellsWideCharsAndSurrogates() {
        // Dead cell returns empty string; wide chars, surrogate pairs, and combining marks map accurately.
        withTerminalSized(5, 3).enterString("abcd中");
        assertEquals("", mTerminal.getScreen().getWordAtLocation(4, 0));
        assertEquals("abcd中", mTerminal.getScreen().getWordAtLocation(0, 0));
        assertEquals("abcd中", mTerminal.getScreen().getWordAtLocation(0, 1));
        assertEquals("abcd中", mTerminal.getScreen().getWordAtLocation(1, 1));
        assertEquals("", mTerminal.getScreen().getWordAtLocation(2, 1));

        withTerminalSized(5, 3).enterString("abc 😀x");
        assertEquals("abc", mTerminal.getScreen().getWordAtLocation(2, 0));
        assertEquals("", mTerminal.getScreen().getWordAtLocation(3, 0));
        assertEquals("", mTerminal.getScreen().getWordAtLocation(4, 0));
        assertEquals("😀x", mTerminal.getScreen().getWordAtLocation(0, 1));
        assertEquals("😀x", mTerminal.getScreen().getWordAtLocation(1, 1));
        assertEquals("😀x", mTerminal.getScreen().getWordAtLocation(2, 1));

        withTerminalSized(5, 3).enterString("a\u0301b\u0301c d\u0301ef");
        assertEquals("a\u0301b\u0301c", mTerminal.getScreen().getWordAtLocation(1, 0));
        assertEquals("d\u0301ef", mTerminal.getScreen().getWordAtLocation(4, 0));
        assertEquals("d\u0301ef", mTerminal.getScreen().getWordAtLocation(1, 1));
    }

    public void testSelectiveEraseScreenFillAndHorizontalMarginAutowrap() {
        // DECSEL clears wrap when right edge is unprotected, preserves wrap when protected.
        withTerminalSized(5, 3).enterString("abcdef\033[1;1H\033[?2K");
        assertFalse(mTerminal.getScreen().getLineWrap(0));
        assertEquals("f", mTerminal.getScreen().getTranscriptText());

        withTerminalSized(5, 3).enterString("abcd\033[1\"qef\033[0\"q\033[1;1H\033[?2K");
        assertTrue(mTerminal.getScreen().getLineWrap(0));
        assertEquals("ef", mTerminal.getScreen().getTranscriptText());

        // Fully protected wide-char dead-cell wrap survives DECSEL intact; unprotected clears wrap.
        withTerminalSized(5, 3).enterString("\033[1\"qabcd中\033[0\"q\033[1;1H\033[?2K");
        assertTrue(mTerminal.getScreen().getLineWrap(0));
        assertTrue(mTerminal.getScreen().hasWideCharSkippedLastCol(0));
        assertEquals("abcd中", mTerminal.getSelectedText(0, 0, 4, 1));

        withTerminalSized(5, 3).enterString("abcd中\033[1;1H\033[?2K");
        assertFalse(mTerminal.getScreen().getLineWrap(0));
        assertEquals("中", mTerminal.getScreen().getTranscriptText());

        // DECERA, DECSERA, DECFRA, and DECALN clear wraps when overwriting right edge.
        withTerminalSized(5, 3).enterString("abcdef\033[1;1;1;5$z");
        assertFalse(mTerminal.getScreen().getLineWrap(0));

        withTerminalSized(5, 3).enterString("abcd\033[1\"qef\033[0\"q\033[1;1;1;5${");
        assertTrue(mTerminal.getScreen().getLineWrap(0));

        withTerminalSized(5, 3).enterString("abcdef\033[88;1;1;1;5$x");
        assertFalse(mTerminal.getScreen().getLineWrap(0));

        withTerminalSized(5, 2).enterString("abcdef\033#8");
        assertLineWraps(false, false);

        // Horizontal-margin autowrap inside sub-box does not mark physical row as soft-wrapped.
        withTerminalSized(4, 4).enterString("ABCD\r\nEFGH\r\nIJKL\r\nMNOP\033[?6h\033[2;3r\033[?69h\033[2;3sQRST");
        assertLinesAre("ABCD", "EQRH", "ISTL", "MNOP");
        assertFalse(mTerminal.getScreen().getLineWrap(1));
    }

    public void testProtectedWideGlyphSelectiveEraseAndDecsedMultiRowBounds() {
        // MF4: Protected wide character occupying last two physical columns survives DECSEL and DECSERA with wrap intact.
        withTerminalSized(5, 3).enterString("abc\033[1\"q中F\033[0\"q\033[1;1H\033[?2K");
        assertTrue(mTerminal.getScreen().getLineWrap(0));
        assertEquals("中F", mTerminal.getScreen().getTranscriptText());

        withTerminalSized(5, 3).enterString("abc\033[1\"q中F\033[0\"q\033[1;1;1;5${");
        assertTrue(mTerminal.getScreen().getLineWrap(0));
        assertEquals("中F", mTerminal.getScreen().getTranscriptText());

        // Partial DECSERA touching only the trailing half of a protected wide character also preserves it and wrap.
        withTerminalSized(5, 3).enterString("abc\033[1\"q中F\033[0\"q\033[1;5;1;5${");
        assertTrue(mTerminal.getScreen().getLineWrap(0));
        assertEquals("abc中F", mTerminal.getScreen().getTranscriptText());

        // Protected wide character ending at effective last column (with dead skipped cell at col 4) survives DECSEL.
        withTerminalSized(5, 3).enterString("ab\033[1\"q中国\033[0\"q\033[1;1H\033[?2K");
        assertTrue(mTerminal.getScreen().getLineWrap(0));
        assertTrue(mTerminal.getScreen().hasWideCharSkippedLastCol(0));
        assertEquals("中国", mTerminal.getScreen().getTranscriptText());

        // SF1: DECSED mode 1 (start of display to cursor) erases full width of preceding rows and clears their wrap.
        withTerminalSized(5, 3).enterString("abcdefghijk\033[2;3H\033[?1J");
        assertFalse(mTerminal.getScreen().getLineWrap(0));
        assertTrue(mTerminal.getScreen().getLineWrap(1));
        assertLinesAre("     ", "   ij", "k    ");
        assertEquals("ijk", mTerminal.getScreen().getTranscriptText());

        // SF1: DECSED mode 0 (cursor to end of display) erases full width of following rows.
        withTerminalSized(5, 3).enterString("abcdefghijk\033[2;3H\033[?0J");
        assertTrue(mTerminal.getScreen().getLineWrap(0));
        assertFalse(mTerminal.getScreen().getLineWrap(1));
        assertLinesAre("abcde", "fg   ", "     ");
        assertEquals("abcdefg", mTerminal.getScreen().getTranscriptText());
    }

    public void testMarginAutowrapBackspaceAndLifecycleInvalidation() {
        // SF2: Backspace across DECLRMM horizontal-margin autowrap rewinds cursor without physical mLineWrap.
        withTerminalSized(5, 3).enterString("\033[?6h\033[?69h\033[2;4sABCD\b\bZ");
        assertLinesAre(" ABZ ", " D   ", "     ");
        assertFalse(mTerminal.getScreen().getLineWrap(0));

        // MF-R2-3: ED (clear screen), alt-buffer switch, EL (erase line), DECLRMM reset, and in-place right-margin
        // overwrite all invalidate stale margin wrap so subsequent BS stays on row 1.
        withTerminalSized(5, 3).enterString("\033[?6h\033[?69h\033[2;4sABCD\033[2J\033[2;1H\bZ");
        assertLinesAre("     ", " Z   ", "     ");

        withTerminalSized(5, 3).enterString("\033[?6h\033[?69h\033[2;4sABCD\033[?1049h\033[2;1H\bZ");
        assertLinesAre("     ", " Z   ", "     ");

        withTerminalSized(5, 3).enterString("\033[?6h\033[?69h\033[2;4sABCD\033[1;1H\033[2K\033[2;1H\bZ");
        assertLinesAre("     ", " Z   ", "     ");

        withTerminalSized(5, 3).enterString("\033[?6h\033[?69h\033[2;4sABCD\033[?69l\033[?69h\033[2;4s\033[2;1H\bZ");
        assertLinesAre(" ABC ", " Z   ", "     ");

        withTerminalSized(5, 3).enterString("\033[?6h\033[?69h\033[2;4sABCD\033[1;3HX\033[2;1H\bZ");
        assertLinesAre(" ABX ", " Z   ", "     ");

        // Selective erase skipping a protected right-margin cell preserves margin autowrap backspace.
        withTerminalSized(5, 3).enterString("\033[?6h\033[?69h\033[2;4sAB\033[1\"qCD\033[0\"q\033[1;1H\033[?2K\033[2;1H\bZ");
        assertLinesAre("   Z ", " D   ", "     ");

        // MF-R3-1: Overlapping vertical shifts inside horizontal margins (DL, auto-scroll, IL, SD, RI) preserve shifted wraps.
        withTerminalSized(5, 3).enterString("\033[?6h\033[?69h\033[2;4sABCDEFG\033[1;1H\033[M\033[2;1H\bZ");
        assertLinesAre(" DEZ ", " G   ", "     ");

        withTerminalSized(5, 3).enterString("\033[?6h\033[?69h\033[2;4sABCDEFGHIJ\033[2;1H\bZ");
        assertLinesAre(" DEZ ", " GHI ", " J   ");

        withTerminalSized(5, 4).enterString("\033[?6h\033[?69h\033[2;4sABCDEFG\033[1;1H\033[L\033[4;1H\bZ");
        assertLinesAre("     ", " ABC ", " DEZ ", " G   ");

        withTerminalSized(5, 4).enterString("\033[?6h\033[?69h\033[2;4sABCDEFG\033[T\033[4;1H\bZ");
        assertLinesAre("     ", " ABC ", " DEZ ", " G   ");

        withTerminalSized(5, 4).enterString("\033[?6h\033[?69h\033[2;4sABCDEFG\033[1;1H\033M\033[4;1H\bZ");
        assertLinesAre("     ", " ABC ", " DEZ ", " G   ");

        // MF-R4-2: Horizontal margins combined with DECSTBM vertical scroll regions break wraps across fixed boundaries.
        withTerminalSized(5, 3).enterString("\033[?6h\033[?69h\033[2;4sABCD\033[2;3r\033[L\033[r\033[2;1H\bZ");
        assertLinesAre(" ABC ", " Z   ", " D   ");

        withTerminalSized(5, 3).enterString("\033[?6h\033[?69h\033[2;4sABCDEFG\033[2;3r\033[M\033[r\033[2;1H\bZ");
        assertLinesAre(" ABC ", " Z   ", "     ");

        withTerminalSized(5, 3).enterString("\033[?6h\033[?69h\033[2;4sABCDEFG\033[1;2r\033[S\033[2;1H\bZ");
        assertLinesAre(" DEF ", " Z   ", " G   ");

        withTerminalSized(5, 3).enterString("\033[?6h\033[?69h\033[2;4sABCDEFG\033[1;2r\033[2;1H\n\033[2;1H\bZ");
        assertLinesAre(" DEF ", " Z   ", " G   ");

        withTerminalSized(5, 3).enterString("\033[?6h\033[?69h\033[2;4sABCDEFG\033[1;2r\033[2;1H\033D\033[2;1H\bZ");
        assertLinesAre(" DEF ", " Z   ", " G   ");

        // MF-R3-2: Changing DECSLRM or toggling DECLRMM while in alternate screen invalidates stale main-screen margin wraps.
        withTerminalSized(5, 3).enterString("\033[?6h\033[?69h\033[2;4sABCD\033[?1049h\033[1;4s\033[?1049l\033[2;1H\bZ");
        assertLinesAre(" ABC ", "ZD   ", "     ");

        withTerminalSized(5, 3).enterString("\033[?6h\033[?69h\033[2;4sABCD\033[?1049h\033[?69l\033[?69h\033[2;4s\033[?1049l\033[2;1H\bZ");
        assertLinesAre(" ABC ", " Z   ", "     ");

        // MF-R5-1: Horizontal-margin vertical shifts (DL, 2M, SU, 2S, LF, IND) overwriting the physical right-edge
        // wrap boundary invalidate stale physical mLineWrap for both selection copy and subsequent full-width BS.
        for (String op : new String[] {"\033[M", "\033[2M", "\033[S", "\033[2S", "\033[2;2H\n", "\033[2;2H\033D"}) {
            withTerminalSized(5, 3).enterString("abcdeF\033[?69h\033[2;5s\033[1;2r\033[1;2H" + op + "\033[?69l\033[r");
            assertFalse("Stale physical wrap must be cleared for op=" + op, mTerminal.getScreen().getLineWrap(0));
            assertEquals("a\nF", mTerminal.getScreen().getTranscriptText());
            enterString("\033[2;1H\bZ");
            assertLinesAre("a    ", "Z    ", "     ");
        }

        // MF-R5-2: Horizontal-margin wide-char dead-cell autowrap preserves backspace across DECSEL when all
        // written cells are protected, and breaks wrap when the effective last cell before the dead cell is erased.
        withTerminalSized(5, 3).enterString("\033[?6h\033[?69h\033[2;4s\033[1\"qAB中\033[0\"q\033[1;1H\033[?2K\033[2;1H\bZ");
        assertLinesAre(" ABZ ", " 中  ", "     ");

        for (String eraseEffectiveEnd : new String[] {"\033[1;2H\033[X", "\033[1;2;1;2$z", "\033[1;2;1;2${"}) {
            withTerminalSized(5, 3).enterString("\033[?6h\033[?69h\033[2;4sAB中" + eraseEffectiveEnd + "\033[2;1H\bZ");
            assertLinesAre(" A   ", " Z   ", "     ");
        }
    }

    public void testScrollRegionBoundsIgnoredLineOpsAndMarginWideGlyphClipping() {
        // SF3: IL, DL, and RI outside the vertical scrolling region do not shift or scroll the region; RI above topMargin steps up.
        withTerminalSized(5, 4).enterString("11111\r\n22222\r\n33333\r\n44444\033[2;3r\033[1;1H\033[L\033[M\033M");
        assertLinesAre("11111", "22222", "33333", "44444");
        assertCursorAt(0, 0);

        // SF-R2-2: Ignored IL/DL outside the scroll region preserve pending mAboutToAutoWrap state.
        withTerminalSized(5, 3).enterString("\033[2;3rABCDE\033[LF");
        assertLinesAre("ABCDE", "F    ", "     ");
        assertTrue(mTerminal.getScreen().getLineWrap(0));
        assertEquals("ABCDEF", mTerminal.getScreen().getTranscriptText());
        withTerminalSized(5, 3).enterString("\033[2;3rABCDE\033[MF");
        assertLinesAre("ABCDE", "F    ", "     ");
        assertTrue(mTerminal.getScreen().getLineWrap(0));
        assertEquals("ABCDEF", mTerminal.getScreen().getTranscriptText());

        // SF3: IL and DL inside DECLRMM left/right margins shift only the margin columns.
        withTerminalSized(5, 4).enterString("ABCDE\r\nFGHIJ\r\nKLMNO\r\nPQRST\033[2;3r\033[?69h\033[2;4s\033[2;2H\033[L");
        assertLinesAre("ABCDE", "F   J", "KGHIO", "PQRST");
        withTerminalSized(5, 4).enterString("ABCDE\r\nFGHIJ\r\nKLMNO\r\nPQRST\033[2;3r\033[?69h\033[2;4s\033[2;2H\033[M");
        assertLinesAre("ABCDE", "FLMNJ", "K   O", "PQRST");

        // SF-R2-2: Wide glyphs straddling right or left DECLRMM margins blank split destination cells on IL, DL, and RI.
        withTerminalSized(5, 3).enterString("ABC中\r\nFGHIJ\r\nKLMNO\033[?69h\033[2;4s\033[1;2H\033[L");
        assertLinesAre("A    ", "FBC J", "KGHIO");
        withTerminalSized(5, 3).enterString("ABCDE\r\nFGH中\r\nKLMNO\033[?69h\033[2;4s\033[1;2H\033[M");
        assertLinesAre("AGH E", "FLMN ", "K   O");
        withTerminalSized(5, 3).enterString("ABC中\r\nFGHIJ\r\nKLMNO\033[?69h\033[2;4s\033[1;2H\033M");
        assertLinesAre("A    ", "FBC J", "KGHIO");
        withTerminalSized(5, 3).enterString("中\u0301CDE\r\nFGHIJ\r\nKLMNO\033[?69h\033[2;4s\033[1;2H\033[L");
        assertLinesAre("    E", "F CDJ", "KGHIO");

        // MF-R4-3: Horizontal-margin IL, SD, and RI preserve per-column visual attributes of intact wide glyphs,
        // and subsequent DECSERA retains those per-column attributes.
        for (String moveSeq : new String[] {"\033[1;1H\033[L", "\033[T", "\033[1;1H\033M"}) {
            withTerminalSized(5, 3).enterString("\033[?6h\033[?69h\033[2;4sA中\033[1;3;1;3;7$r\033[2;1H\033[2K" + moveSeq);
            assertEquals(0, TextStyle.decodeEffect(getStyleAt(1, 2)) & TextStyle.CHARACTER_ATTRIBUTE_INVERSE);
            assertEquals(TextStyle.CHARACTER_ATTRIBUTE_INVERSE, TextStyle.decodeEffect(getStyleAt(1, 3)) & TextStyle.CHARACTER_ATTRIBUTE_INVERSE);
            enterString("\033[2;2;2;3${");
            assertEquals(0, TextStyle.decodeEffect(getStyleAt(1, 2)) & TextStyle.CHARACTER_ATTRIBUTE_INVERSE);
            assertEquals(TextStyle.CHARACTER_ATTRIBUTE_INVERSE, TextStyle.decodeEffect(getStyleAt(1, 3)) & TextStyle.CHARACTER_ATTRIBUTE_INVERSE);
        }
    }

    public void testDecalnClearsHistoryBoundaryWrap() {
        withTerminalSized(5, 4).enterString("abcdefghijklmnopqrstu\033#8");
        assertFalse(mTerminal.getScreen().getLineWrap(-1));
        assertEquals("abcde\nEEEEE\nEEEEE\nEEEEE\nEEEEE", mTerminal.getScreen().getTranscriptText());
    }

    public void testGetWordAtLocationSupportsNegativeTranscriptRow() {
        withTerminalSized(5, 2).enterString("abcdefghijk");
        assertEquals("abcdefghijk", mTerminal.getScreen().getWordAtLocation(0, -1));

        // SF-R4-2: Long multi-hundred-row wrapped token in scrollback resolves linearly without O(N^2) string copies.
        mTerminal = new TerminalEmulator(mOutput, 10, 4, 10, 20, 800, null);
        StringBuilder longToken = new StringBuilder(5000);
        for (int i = 0; i < 5000; i++) longToken.append((char) ('a' + (i % 26)));
        String expectedWord = longToken.toString();
        enterString(expectedWord);
        assertEquals(expectedWord, mTerminal.getScreen().getWordAtLocation(2, 3));
        assertEquals(expectedWord, mTerminal.getScreen().getWordAtLocation(2, -100));
    }

    public void testWideGlyphProtectionInheritanceAndBoundaryEraseWrapBreaking() {
        // MF-R2-1: Unprotected wide glyph overwriting a protected trailing cell does NOT inherit protection.
        withTerminalSized(5, 3).enterString("abcd\033[1\"qX\033[0\"q\033[1;4H中F\033[1;1H\033[?2K");
        assertFalse(mTerminal.getScreen().getLineWrap(0));
        assertEquals("F", mTerminal.getScreen().getTranscriptText());

        // Reverse direction: protected wide glyph overwriting unprotected cells protects both columns.
        withTerminalSized(5, 3).enterString("abcXY\033[1;4H\033[1\"q中F\033[0\"q\033[1;1H\033[?2K");
        assertTrue(mTerminal.getScreen().getLineWrap(0));
        assertEquals("中F", mTerminal.getScreen().getTranscriptText());

        // Overwriting the leading half of a protected wide glyph with an unprotected width-1 char clears
        // protection on the split trailing space so DECSEL erases the whole row and breaks wrap.
        withTerminalSized(5, 3).enterString("abc\033[1\"q中F\033[0\"q\033[1;4HA\033[1;1H\033[?2K");
        assertFalse(mTerminal.getScreen().getLineWrap(0));
        assertEquals("F", mTerminal.getScreen().getTranscriptText());

        // MF-R2-2: Partial erase of wide lead cell, effective last col before dead cell, and non-selective
        // DECERA/DECFRA/ECH/EL on dead or boundary cells break stale soft-wrap.
        withTerminalSized(5, 3).enterString("abc中F\033[1;4;1;4${");
        assertFalse(mTerminal.getScreen().getLineWrap(0));
        assertEquals("abc\nF", mTerminal.getScreen().getTranscriptText());

        withTerminalSized(5, 3).enterString("abcd中\033[1;4;1;4${");
        assertFalse(mTerminal.getScreen().getLineWrap(0));
        assertEquals("abc\n中", mTerminal.getScreen().getTranscriptText());

        withTerminalSized(5, 3).enterString("abcd中\033[1;5;1;5$z");
        assertFalse(mTerminal.getScreen().getLineWrap(0));
        assertEquals("abcd\n中", mTerminal.getScreen().getTranscriptText());

        withTerminalSized(5, 3).enterString("abcd中\033[88;1;5;1;5$x");
        assertFalse(mTerminal.getScreen().getLineWrap(0));
        assertEquals("abcdX\n中", mTerminal.getScreen().getTranscriptText());

        withTerminalSized(5, 3).enterString("abc中F\033[1;4H\033[1X");
        assertFalse(mTerminal.getScreen().getLineWrap(0));
        assertEquals("abc\nF", mTerminal.getScreen().getTranscriptText());

        withTerminalSized(5, 3).enterString("abcd中\033[1;4H\033[1X");
        assertFalse(mTerminal.getScreen().getLineWrap(0));
        assertEquals("abc\n中", mTerminal.getScreen().getTranscriptText());

        // MF-R3-3: Unprotected combining marks (including ignored 16th overflow combining mark) do NOT strip
        // protection from an existing protected wide glyph.
        withTerminalSized(5, 3).enterString("abc\033[1\"q中\033[0\"q\u0301F\033[1;1H\033[?2K");
        assertTrue(mTerminal.getScreen().getLineWrap(0));
        assertEquals("中\u0301F", mTerminal.getScreen().getTranscriptText());

        String fifteenMarks = "\u0301\u0301\u0301\u0301\u0301\u0301\u0301\u0301\u0301\u0301\u0301\u0301\u0301\u0301\u0301";
        withTerminalSized(5, 3).enterString("abc\033[1\"q中" + fifteenMarks + "\033[0\"q\u0300F\033[1;1H\033[?2K");
        assertTrue(mTerminal.getScreen().getLineWrap(0));
        assertEquals("中" + fifteenMarks + "F", mTerminal.getScreen().getTranscriptText());

        // MF-R3-4 & SF-R3-1: DECSERA preserves per-column visual attributes across full and partial wide-glyph
        // erases, and erasing all non-ASCII glyphs restores the row's single-width fast-path flag.
        withTerminalSized(5, 3).enterString("abc中F\033[1;5;1;5;7$r\033[1;4;1;5${");
        assertFalse(mTerminal.getScreen().getLineWrap(0));
        assertEquals(0, TextStyle.decodeEffect(getStyleAt(0, 3)) & TextStyle.CHARACTER_ATTRIBUTE_INVERSE);
        assertEquals(TextStyle.CHARACTER_ATTRIBUTE_INVERSE, TextStyle.decodeEffect(getStyleAt(0, 4)) & TextStyle.CHARACTER_ATTRIBUTE_INVERSE);
        assertFalse(mTerminal.getScreen().allocateFullLineIfNecessary(mTerminal.getScreen().externalToInternalRow(0)).mHasNonOneWidthOrSurrogateChars);

        withTerminalSized(5, 3).enterString("abc中F\033[1;5;1;5;1$r\033[1;4;1;4${");
        assertFalse(mTerminal.getScreen().getLineWrap(0));
        assertEquals(0, TextStyle.decodeEffect(getStyleAt(0, 3)) & TextStyle.CHARACTER_ATTRIBUTE_BOLD);
        assertEquals(TextStyle.CHARACTER_ATTRIBUTE_BOLD, TextStyle.decodeEffect(getStyleAt(0, 4)) & TextStyle.CHARACTER_ATTRIBUTE_BOLD);

        // MF-R4-1: Thousands of repeated partial EL and DECSEL erases on a complex row containing a wide glyph
        // never grow the underlying mText array capacity beyond its initial allocation.
        withTerminalSized(80, 3).enterString("中");
        TerminalRow complexRow = mTerminal.getScreen().allocateFullLineIfNecessary(mTerminal.getScreen().externalToInternalRow(0));
        int initialCapacity = complexRow.mText.length;
        assertEquals(120, initialCapacity);
        for (int i = 0; i < 4096; i++) {
            enterString("\033[K");
            enterString("\033[?0K");
        }
        assertEquals(initialCapacity, complexRow.mText.length);
        assertEquals(79, complexRow.getSpaceUsed());

        // SF-R5-1: Wide glyph overwriting a single-width character that carried combining marks (including 15 marks
        // at MAX_COMBINING_CHARACTERS_PER_COLUMN) removes all old combining marks without contaminating the new wide glyph.
        withTerminalSized(5, 3).enterString("\033[?6h\033[?69h\033[2;4sA中\u0300\033[2;1Hxyu\u0301\033[1;1H\033[L");
        assertEquals("A中\u0300", mTerminal.getSelectedText(1, 1, 3, 1));

        String fifteenAcute = "\u0301\u0301\u0301\u0301\u0301\u0301\u0301\u0301\u0301\u0301\u0301\u0301\u0301\u0301\u0301";
        withTerminalSized(5, 3).enterString("\033[?6h\033[?69h\033[2;4sA中\u0300\033[2;1Hxyu" + fifteenAcute + "\033[1;1H\033[L");
        assertEquals("A中\u0300", mTerminal.getSelectedText(1, 1, 3, 1));
    }
}
