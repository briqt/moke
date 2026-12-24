package com.briqt.moke.ui

import com.briqt.moke.terminal.FontCatalog
import com.briqt.moke.terminal.TerminalThemes
import com.briqt.moke.terminal.isSafeFontId
import kotlin.math.abs
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewerAppearanceTest {

    private val hexColorRegex = Regex("^#[0-9A-F]{6}$")

    private fun rgbDistance(hexA: String, hexB: String): Int {
        val a = parseArgbHex(hexA)
        val b = parseArgbHex(hexB)
        val dr = abs(((a ushr 16) and 0xFF) - ((b ushr 16) and 0xFF))
        val dg = abs(((a ushr 8) and 0xFF) - ((b ushr 8) and 0xFF))
        val db = abs((a and 0xFF) - (b and 0xFF))
        return dr + dg + db
    }

    @Test
    fun `both defaults and the monochrome owl scheme fall back to the built-in viewer palette`() {
        assertNull(resolveViewerCodePalette(null))
        assertNull(resolveViewerCodePalette(""))
        assertNull(resolveViewerCodePalette(TerminalThemes.DEFAULT_ID))
        assertNull(resolveViewerCodePalette(TerminalThemes.inTone(TerminalThemes.DEFAULT_LIGHT_ID, "paper")))
        assertNull(resolveViewerCodePalette("owl"))
        assertNull(resolveViewerCodePalette("nonexistent_scheme"))
    }

    @Test
    fun `all 18 curated terminal color schemes produce distinct legible syntax and gutter colors`() {
        val curated = TerminalThemes.all.filter { it.id != TerminalThemes.DEFAULT_ID && it.id != TerminalThemes.DEFAULT_LIGHT_ID && it.id != "owl" }
        assertEquals(18, curated.size)

        for (scheme in curated) {
            val palette = resolveViewerCodePalette(scheme.id)
            assertNotNull("Expected palette for ${scheme.id}", palette)
            palette!!
            assertEquals(scheme.id, palette.schemeId)
            assertEquals(scheme.isDark, palette.isDark)

            val hexFields = listOf(
                palette.bg,
                palette.preBg,
                palette.fg,
                palette.gutter,
                palette.comment,
                palette.lifted,
                palette.hairline,
                palette.outline,
                palette.keyword,
                palette.string,
                palette.number,
                palette.type,
                palette.func,
                palette.inserted,
                palette.deleted,
            )
            for (color in hexFields) {
                assertTrue("Invalid hex $color in ${scheme.id}", hexColorRegex.matches(color))
            }

            // Guard against Solarized ansi[8] == bg pitfall: gutter & comments must always stand out from bg.
            assertNotEquals("Gutter equals bg in ${scheme.id}", palette.bg, palette.gutter)
            assertNotEquals("Comment equals bg in ${scheme.id}", palette.bg, palette.comment)
            assertTrue(
                "Gutter contrast too low in ${scheme.id}: ${palette.gutter} vs ${palette.bg}",
                rgbDistance(palette.bg, palette.gutter) >= 80,
            )
            assertTrue(
                "Comment contrast too low in ${scheme.id}: ${palette.comment} vs ${palette.bg}",
                rgbDistance(palette.bg, palette.comment) >= 110,
            )
        }
    }

    @Test
    fun `buildAppearanceJson serializes font ids and null or curated palette`() {
        val defaultJson = buildAppearanceJson(
            ground = ViewerGround(true, mapOf("bg" to "#111111")),
            primaryFontId = "",
            fallbackFontId = "",
            schemeId = TerminalThemes.DEFAULT_ID,
        )
        assertEquals("dark", defaultJson.getString("theme"))
        assertEquals(FontCatalog.DEFAULT_ID, defaultJson.getString("primaryFontId"))
        assertEquals("", defaultJson.getString("fallbackFontId"))
        assertTrue(defaultJson.isNull("palette"))

        val tokyoJson = buildAppearanceJson(
            ground = ViewerGround(false, mapOf("bg" to "#F7F7F7")),
            primaryFontId = "fira_code",
            fallbackFontId = "maple_mono",
            schemeId = "tokyo_night",
        )
        assertEquals("light", tokyoJson.getString("theme"))
        assertEquals("fira_code", tokyoJson.getString("primaryFontId"))
        assertEquals("maple_mono", tokyoJson.getString("fallbackFontId"))
        val p = tokyoJson.getJSONObject("palette")
        assertEquals("tokyo_night", p.getString("schemeId"))
        assertEquals("#1A1B26", p.getString("bg"))
        assertEquals("#BB9AF7", p.getString("keyword"))
        assertEquals("#9ECE6A", p.getString("string"))
        assertNotEquals(JSONObject.NULL, p)
    }

    @Test
    fun `isSafeFontId accepts catalog and user font IDs and rejects path traversal`() {
        for (spec in FontCatalog.all) {
            assertTrue("Catalog font ${spec.id} must be accepted", isSafeFontId(spec.id))
        }
        assertTrue(isSafeFontId("user_a1b2c3d4"))
        assertTrue(isSafeFontId("custom-font_01"))

        for (bad in listOf("", "   ", ".", "..", "../secret", "a/b", "a\\b", "bad\u0000id", "bad\nid")) {
            assertFalse("Expected unsafe font ID for '$bad'", isSafeFontId(bad))
        }
    }
}
