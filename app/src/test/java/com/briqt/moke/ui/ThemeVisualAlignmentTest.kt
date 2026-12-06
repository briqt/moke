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
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeVisualAlignmentTest {
    private val uiDir: File = listOf(
        File("src/main/java/com/briqt/moke/ui"),
        File("app/src/main/java/com/briqt/moke/ui"),
    ).first { it.isDirectory }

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

    @Test
    fun `popup menus route through MokeDropdownMenu or bordered menu containers`() {
        val rawMenuCall = Regex("(?<![A-Za-z0-9_.])DropdownMenu\\s*\\(")
        uiDir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" && it.name != "Components.kt" }
            .forEach { file ->
                assertFalse(
                    "Raw DropdownMenu call in ${file.name} would miss unified border/container styling",
                    rawMenuCall.containsMatchIn(file.readText()),
                )
            }
    }

    @Test
    fun `configuration editor screens use unified segmented choices instead of FilterChip`() {
        listOf("HostEditScreen.kt", "NetworkScreens.kt", "KeyScreens.kt", "SyncScreens.kt").forEach { name ->
            val text = File(uiDir, name).readText()
            assertFalse("$name should use MokeSegmentedChoices instead of FilterChip", text.contains("FilterChip("))
        }
    }

    @Test
    fun `notification dot delegates to Material3 6dp Badge so BadgedBox anchors at top-right corner`() {
        val components = File(uiDir, "Components.kt").readText()
        val home = File(uiDir, "HomeScreen.kt").readText()
        assertTrue("Dot() must delegate to Material 3 Badge()", components.contains("Badge("))
        assertFalse("Dot() must not expose custom >6dp size parameter that breaks BadgedBox offset", components.contains("Dot(size"))
        assertFalse("HomeScreen BadgedBox must not pass >6dp Dot size", home.contains("Dot(size"))
    }
}
