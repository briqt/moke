package com.briqt.moke.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import com.briqt.moke.ui.theme.InkDanger
import com.briqt.moke.ui.theme.InkOk
import com.briqt.moke.ui.theme.InkSeal
import com.briqt.moke.ui.theme.OnSealFill
import com.briqt.moke.ui.theme.Palette
import com.briqt.moke.ui.theme.PaperDanger
import com.briqt.moke.ui.theme.PaperOk
import com.briqt.moke.ui.theme.PaperSeal
import com.briqt.moke.ui.theme.SealFill
import com.briqt.moke.ui.theme.Tone
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeVisualAlignmentTest {
    private fun contrast(a: Color, b: Color): Float {
        val hi = maxOf(a.luminance(), b.luminance())
        val lo = minOf(a.luminance(), b.luminance())
        return (hi + 0.05f) / (lo + 0.05f)
    }

    private fun Palette.grounds(): List<Pair<String, Color>> = listOf(
        "page" to page,
        "pane" to pane,
        "sheet" to sheet,
        "menu" to menu,
        "dialog" to dialog,
        "control" to control,
        "lifted" to lifted,
    )

    @Test
    fun darkSurfacesIncreaseInLuminanceAcrossEveryTone() {
        for (tone in Tone.entries) {
            val c = tone.dark
            assertTrue("${tone.id} dark page < pane", c.page.luminance() < c.pane.luminance())
            assertTrue("${tone.id} dark pane < sheet", c.pane.luminance() < c.sheet.luminance())
            assertTrue("${tone.id} dark sheet <= menu", c.sheet.luminance() <= c.menu.luminance())
            assertTrue("${tone.id} dark menu <= dialog", c.menu.luminance() <= c.dialog.luminance())
            assertTrue("${tone.id} dark dialog < control", c.dialog.luminance() < c.control.luminance())
            assertTrue("${tone.id} dark control < lifted", c.control.luminance() < c.lifted.luminance())
        }
    }

    @Test
    fun lightSurfacesOrderOverlaysAbovePageAndDepressControlsAcrossEveryTone() {
        for (tone in Tone.entries) {
            val c = tone.light
            assertTrue("${tone.id} light page < pane", c.page.luminance() < c.pane.luminance())
            assertTrue("${tone.id} light pane <= sheet", c.pane.luminance() <= c.sheet.luminance())
            assertTrue("${tone.id} light sheet <= menu", c.sheet.luminance() <= c.menu.luminance())
            assertTrue("${tone.id} light menu <= dialog", c.menu.luminance() <= c.dialog.luminance())
            assertTrue("${tone.id} light pane < dialog", c.pane.luminance() < c.dialog.luminance())
            assertTrue("${tone.id} light control < page", c.control.luminance() < c.page.luminance())
            assertTrue("${tone.id} light lifted < page", c.lifted.luminance() < c.page.luminance())
        }
    }

    @Test
    fun textAndMutedKeepContrastOnEveryGroundAcrossEveryTone() {
        for (tone in Tone.entries) {
            for ((mode, palette) in listOf("dark" to tone.dark, "light" to tone.light)) {
                for ((role, fg) in listOf("text" to palette.text, "muted" to palette.muted)) {
                    for ((ground, bg) in palette.grounds()) {
                        val ratio = contrast(fg, bg)
                        assertTrue("${tone.id} $mode $role on $ground contrast $ratio < 4.5", ratio >= 4.5f)
                    }
                }
            }
        }
    }

    @Test
    fun statusColorsKeepContrastOnPageAndPaneAcrossEveryTone() {
        for (tone in Tone.entries) {
            val checks = listOf(
                Triple("dark", tone.dark, listOf(Triple("InkOk", InkOk, 4.5f), Triple("InkDanger", InkDanger, 4.5f), Triple("InkSeal", InkSeal, 3.0f))),
                Triple("light", tone.light, listOf(Triple("PaperOk", PaperOk, 4.5f), Triple("PaperDanger", PaperDanger, 4.5f), Triple("PaperSeal", PaperSeal, 3.0f))),
            )
            for ((mode, palette, statuses) in checks) {
                for ((name, color, minRatio) in statuses) {
                    for ((ground, bg) in listOf("page" to palette.page, "pane" to palette.pane)) {
                        val ratio = contrast(color, bg)
                        assertTrue("${tone.id} $mode $name on $ground contrast $ratio < $minRatio", ratio >= minRatio)
                    }
                }
            }
        }
    }

    @Test
    fun sealBadgeKeepsWhiteLabelContrast() {
        val ratio = contrast(OnSealFill, SealFill)
        assertTrue("OnSealFill on SealFill contrast $ratio < 4.5", ratio >= 4.5f)
    }
}
