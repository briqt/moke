package com.termux.view;

import org.junit.Test;
import static org.junit.Assert.*;

public class SearchOverlayShiftTest {
    @Test public void translationYAppliesOnlyAtHistoryTopForOccludedInFrameFocus() {
        // Standard viewport: height 1000, lineHeight 36, gridTop 9, overlay 221, history 200, 27 rows.
        assertEquals(212f, SearchOverlayShift.translationY(
            true, 221, 1000, 36, 9, -200, 27, 0f, 200, -200), 0.01f);
        // Row 5 below history top: matchTop = 9 + 5*36 = 189, occluded = 32.
        assertEquals(32f, SearchOverlayShift.translationY(
            true, 221, 1000, 36, 9, -200, 27, 0f, 200, -195), 0.01f);
        // Row 6 below history top: matchTop = 9 + 6*36 = 225 >= 221, no shift needed.
        assertEquals(0f, SearchOverlayShift.translationY(
            true, 221, 1000, 36, 9, -200, 27, 0f, 200, -194), 0.01f);

        // Zero history: row 0 shifts by 212, last row (26) shifts by 0.
        assertEquals(212f, SearchOverlayShift.translationY(
            true, 221, 1000, 36, 9, 0, 27, 0f, 0, 0), 0.01f);
        assertEquals(0f, SearchOverlayShift.translationY(
            true, 221, 1000, 36, 9, 0, 27, 0f, 0, 26), 0.01f);

        // Not at history top (scrolled down by 1 row or by fraction): always 0.
        assertEquals(0f, SearchOverlayShift.translationY(
            true, 221, 1000, 36, 9, -199, 27, 0f, 200, -199), 0.01f);
        assertEquals(0f, SearchOverlayShift.translationY(
            true, 221, 1000, 36, 9, -200, 28, 0.05f, 200, -200), 0.01f);

        // Focus outside frame, absent, search closed, or overlay 0: always 0.
        assertEquals(0f, SearchOverlayShift.translationY(
            true, 221, 1000, 36, 9, -200, 27, 0f, 200, -173), 0.01f);
        assertEquals(0f, SearchOverlayShift.translationY(
            true, 221, 1000, 36, 9, -200, 27, 0f, 200, Integer.MIN_VALUE), 0.01f);
        assertEquals(0f, SearchOverlayShift.translationY(
            false, 221, 1000, 36, 9, -200, 27, 0f, 200, -200), 0.01f);
        assertEquals(0f, SearchOverlayShift.translationY(
            true, 0, 1000, 36, 9, -200, 27, 0f, 200, -200), 0.01f);
    }

    @Test public void translationYCapsByExactPixelsInShortWindows() {
        // Short window: height 258, lineHeight 36, gridTop 9, overlay 221 (6 rows, 37px free below bar).
        // Row 0: matchTop = 9, occluded = 212, maxShift = 258 - 36 - 9 = 213 -> shifts 212 (row at 221..257).
        assertEquals(212f, SearchOverlayShift.translationY(
            true, 221, 258, 36, 9, 0, 6, 0f, 0, 0), 0.01f);
        // Row 5: matchTop = 189, occluded = 32, maxShift = 258 - 36 - 189 = 33 -> shifts 32 (row at 221..257).
        assertEquals(32f, SearchOverlayShift.translationY(
            true, 221, 258, 36, 9, 0, 6, 0f, 0, 5), 0.01f);

        // Ultra-short window: height 240, lineHeight 36, gridTop 9, overlay 221.
        // Max shift = 240 - 36 - 9 = 195 so row stays completely visible at 204..240 without clipping bottom.
        assertEquals(195f, SearchOverlayShift.translationY(
            true, 221, 240, 36, 9, 0, 6, 0f, 0, 0), 0.01f);
    }

    @Test public void revealTargetUsesMeasuredPixelsWithoutExceedingHistoryBounds() {
        // Normal viewport (1000px, 27 rows, lineHeight 36, gridTop 9, overlay 221):
        // Middle match centers at integer offset 16 (intMin=6, intMax=26).
        assertEquals(-96.0, SearchOverlayShift.revealTarget(-80, 0.0, 200, 27, 221, 1000, 36, 9), 1e-6);
        assertTrue(Double.isNaN(SearchOverlayShift.revealTarget(-80, -96.0, 200, 27, 221, 1000, 36, 9)));

        // Oldest match clamps strictly to -history (no scrollback headroom).
        assertEquals(-200.0, SearchOverlayShift.revealTarget(-200, -96.0, 200, 27, 221, 1000, 36, 9), 1e-6);
        assertTrue(Double.isNaN(SearchOverlayShift.revealTarget(-200, -200.0, 200, 27, 221, 1000, 36, 9)));

        // Zero history: stays at 0 (translationY handles clearance).
        assertTrue(Double.isNaN(SearchOverlayShift.revealTarget(0, 0.0, 0, 27, 221, 1000, 36, 9)));

        // Short window (height 258, lineHeight 36, gridTop 9, overlay 221, 6 rows):
        // Middle-of-history match uses exact fractional scroll so row lands completely inside [221, 258].
        double target = SearchOverlayShift.revealTarget(-50, 0.0, 200, 6, 221, 258, 36, 9);
        assertTrue(target >= -200.0 && target <= 0.0);
        double rowTop = 9.0 + (-50 - target) * 36.0;
        assertTrue("rowTop " + rowTop + " must clear 221", rowTop >= 221.0 - 1e-4);
        assertTrue("rowBottom " + (rowTop + 36.0) + " must fit in 258", rowTop + 36.0 <= 258.0 + 1e-4);
        assertTrue(Double.isNaN(SearchOverlayShift.revealTarget(-50, target, 200, 6, 221, 258, 36, 9)));
    }
}
