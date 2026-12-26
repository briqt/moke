package com.briqt.moke.ui

import com.termux.view.TerminalView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClosingImeHeightTest {

    @Test fun `closing extra height matches navigation modes and footer presence`() {
        data class Case(
            val name: String,
            val nav: Int,
            val ime: Int,
            val gestures: Int,
            val hasFooter: Boolean,
            val expectedSpacerAtRest: Int,
            val expectedExtra: Int,
        )
        val margin = 13
        val cases = listOf(
            // Gesture nav leaves a system nav bar (63px): no extra spacer, matches full settled height.
            Case("gesture nav", nav = 63, ime = 961, gestures = 84, hasFooter = true, expectedSpacerAtRest = 0, expectedExtra = 898),
            Case("gesture nav no footer", nav = 63, ime = 961, gestures = 84, hasFooter = false, expectedSpacerAtRest = 0, expectedExtra = 898),
            // Three-button nav (124px): no extra spacer.
            Case("three button", nav = 124, ime = 889, gestures = 124, hasFooter = true, expectedSpacerAtRest = 0, expectedExtra = 765),
            // Hidden gesture pill (nav == 0): reserves 71px above the home-swipe zone.
            Case("no nav bar", nav = 0, ime = 889, gestures = 84, hasFooter = true, expectedSpacerAtRest = 71, expectedExtra = 818),
            // Near end of close with no nav bar (ime < 71): spacer already fills the 71px zone so extra is 0.
            Case("no nav bar tail", nav = 0, ime = 40, gestures = 84, hasFooter = true, expectedSpacerAtRest = 71, expectedExtra = 0),
            Case("no nav bar no footer", nav = 0, ime = 889, gestures = 84, hasFooter = false, expectedSpacerAtRest = 71, expectedExtra = 889),
        )
        for (c in cases) {
            assertEquals("${c.name} spacer", c.expectedSpacerAtRest, homeGestureSpacePx(c.nav, 0, c.gestures, margin))
            assertEquals(
                "${c.name} extra",
                c.expectedExtra,
                closingImeExtraHeightPx(1000, c.nav, c.ime, 0, c.gestures, margin, c.hasFooter),
            )
        }
        assertEquals(31, homeGestureSpacePx(navBottom = 0, imeBottom = 40, gestureBottom = 84, keyMarginPx = margin))
    }

    @Test fun `opening stays unchanged, reversal drops extra, and landscape top bar tracks target`() {
        // Opening IME and mid-flight reversal (target flips open) yield zero extra height.
        assertEquals(0, closingImeExtraHeightPx(1000, navBottom = 63, imeBottom = 0, imeTargetBottom = 961, gestureBottom = 84, keyMarginPx = 13, hasFooter = true))
        assertEquals(0, closingImeExtraHeightPx(1000, navBottom = 63, imeBottom = 400, imeTargetBottom = 961, gestureBottom = 84, keyMarginPx = 13, hasFooter = true))
        assertEquals(337, closingImeExtraHeightPx(1000, navBottom = 63, imeBottom = 400, imeTargetBottom = 0, gestureBottom = 84, keyMarginPx = 13, hasFooter = true))

        // Low landscape top bar returns as soon as target drops to 0, stays visible until an opening IME
        // covers the bar's height (preventing a brief grow), and hides once open.
        assertTrue(showTerminalTopBar(low = true, imeBottom = 0, imeTargetBottom = 0, barHeightPx = 126))
        assertTrue(showTerminalTopBar(low = true, imeBottom = 40, imeTargetBottom = 520, barHeightPx = 126))
        assertFalse(showTerminalTopBar(low = true, imeBottom = 126, imeTargetBottom = 520, barHeightPx = 126))
        assertFalse(showTerminalTopBar(low = true, imeBottom = 520, imeTargetBottom = 520, barHeightPx = 126))
        assertTrue(showTerminalTopBar(low = true, imeBottom = 520, imeTargetBottom = 0, barHeightPx = 126))
        assertTrue(showTerminalTopBar(low = false, imeBottom = 520, imeTargetBottom = 520, barHeightPx = 126))
    }

    @Test fun `closingShiftPx aligns primary rows and leaves sparse or alternate screens unshifted`() {
        assertEquals((48 - 25) * 40, TerminalView.closingShiftPx(48, 25, 40))
        assertEquals(0, TerminalView.closingShiftPx(5, 25, 40))
        assertEquals(0, TerminalView.closingShiftPx(0, 25, 40))
    }
}
