package com.briqt.moke.terminal

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class TerminalPaletteTest {
    private val saved = TerminalPalette.current()

    @After
    fun restoreGlobalPalette() {
        TerminalPalette.replaceForTest(saved)
    }

    private fun loadGolden(): Map<String, IntArray> {
        val stream = checkNotNull(javaClass.getResourceAsStream("palette-golden.txt")) {
            "Missing palette-golden.txt test resource"
        }
        return stream.bufferedReader(Charsets.UTF_8).useLines { lines ->
            lines.filter { it.isNotBlank() }.associate { line ->
                val parts = line.trim().split(' ')
                val id = parts.first()
                val colors = IntArray(parts.size - 1) { idx ->
                    parts[idx + 1].toLong(16).toInt()
                }
                assertEquals("Golden palette size for $id", TerminalPalette.SIZE, colors.size)
                id to colors
            }
        }
    }

    @Test
    fun defaultAndBuiltInThemesMatchFrozen259ColorTables() {
        val golden = loadGolden()
        assertEquals(
            setOf("initial") + TerminalThemes.all.map { it.id },
            golden.keys,
        )

        val defaultColors = TerminalPalette.defaultColors()
        assertArrayEquals("initial default palette", golden.getValue("initial"), defaultColors)
        assertEquals(0xFF6495ED.toInt(), defaultColors[4])
        assertEquals(0xFFFFFFFF.toInt(), defaultColors[TerminalPalette.CURSOR_INDEX])

        for (scheme in TerminalThemes.all) {
            val expected = assertNotNull("Missing golden entry for ${scheme.id}", golden[scheme.id])
                .let { golden.getValue(scheme.id) }
            assertArrayEquals("build(${scheme.id})", expected, TerminalPalette.build(scheme))

            scheme.applyToTerminal()
            assertArrayEquals("applyToTerminal(${scheme.id})", expected, TerminalPalette.current())
            assertEquals("snapshot(${scheme.id})", expected.toList(), TerminalPalette.snapshot())
        }
    }

    @Test
    fun cursorBrightnessThresholdAndPureBlackHandling() {
        // Pure black keeps white cursor even immediately after applying a light theme.
        TerminalThemes.byId(TerminalThemes.DEFAULT_LIGHT_ID).applyToTerminal()
        assertEquals(0xFF000000.toInt(), TerminalPalette.current()[TerminalPalette.CURSOR_INDEX])
        TerminalThemes.byId(TerminalThemes.DEFAULT_ID).applyToTerminal()
        assertEquals(0xFFFFFFFF.toInt(), TerminalPalette.current()[TerminalPalette.CURSOR_INDEX])

        // Grayscale threshold at HSP brightness 130: #818181 (129) -> white, #828282 (130) -> black.
        assertEquals(0xFFFFFFFF.toInt(), TerminalPalette.cursorForBackground(0xFF000000.toInt()))
        assertEquals(0xFFFFFFFF.toInt(), TerminalPalette.cursorForBackground(0xFF818181.toInt()))
        assertEquals(0xFF000000.toInt(), TerminalPalette.cursorForBackground(0xFF828282.toInt()))
        assertEquals(0xFF000000.toInt(), TerminalPalette.cursorForBackground(0xFFFFFFFF.toInt()))

        // Pure channel weights (0.241 R, 0.691 G, 0.068 B):
        // #009C00 (G=156, HSP=129.68) -> white; #009D00 (G=157, HSP=130.51) -> black.
        assertEquals(0xFFFFFFFF.toInt(), TerminalPalette.cursorForBackground(0xFF009C00.toInt()))
        assertEquals(0xFF000000.toInt(), TerminalPalette.cursorForBackground(0xFF009D00.toInt()))
        assertEquals(0xFFFFFFFF.toInt(), TerminalPalette.cursorForBackground(0xFFFF0000.toInt()))
        assertEquals(0xFFFFFFFF.toInt(), TerminalPalette.cursorForBackground(0xFFFF2A00.toInt()))
        assertEquals(0xFF000000.toInt(), TerminalPalette.cursorForBackground(0xFFFF2B00.toInt()))
    }
}
