package com.briqt.moke.ui

import androidx.compose.ui.graphics.luminance
import com.briqt.moke.ui.theme.InkBg
import com.briqt.moke.ui.theme.InkControl
import com.briqt.moke.ui.theme.InkDialog
import com.briqt.moke.ui.theme.InkLifted
import com.briqt.moke.ui.theme.InkMenu
import com.briqt.moke.ui.theme.InkSurface
import com.briqt.moke.ui.theme.InkSurfaceLow
import com.briqt.moke.ui.theme.PaperBg
import com.briqt.moke.ui.theme.PaperDialog
import com.briqt.moke.ui.theme.PaperSurface
import com.briqt.moke.ui.theme.PaperSurfaceLow
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeVisualAlignmentTest {
    @Test
    fun `dark ink surfaces strictly increase in luminance from canvas to card to overlays and controls`() {
        assertTrue(InkBg.luminance() < InkSurface.luminance())
        assertTrue(InkSurface.luminance() < InkSurfaceLow.luminance())
        assertTrue(InkSurfaceLow.luminance() <= InkMenu.luminance())
        assertTrue(InkMenu.luminance() <= InkDialog.luminance())
        assertTrue(InkDialog.luminance() < InkControl.luminance())
        assertTrue(InkControl.luminance() < InkLifted.luminance())
    }

    @Test
    fun `light paper overlays stay brighter than resting cards and page canvas`() {
        assertTrue(PaperBg.luminance() < PaperSurface.luminance())
        assertTrue(PaperSurface.luminance() < PaperSurfaceLow.luminance())
        assertTrue(PaperSurface.luminance() < PaperDialog.luminance())
    }
}
