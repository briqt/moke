package com.briqt.moke.update

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class ReleaseDetailsTest {
    @Test fun highlightsAreTheListItemsBeforeTheFirstHeadingOrTable() {
        val notes = "- **One** with `code`\r\n* Two, [linked](https://example.invalid)\r\n  - nested\r\n+ Three\r\n- Four\r\n\r\n| Platform | Download |\r\n"
        assertEquals(listOf("One with code", "Two, linked", "Three"), releaseHighlights(notes))
        assertEquals(listOf("Only"), releaseHighlights("- Only\n\n### Added\n- not a highlight"))
        assertEquals(emptyList<String>(), releaseHighlights("A paragraph.\n\n### Added\n- not a highlight"))
        assertEquals(emptyList<String>(), releaseHighlights("| A |\n- not a highlight"))
        assertEquals(emptyList<String>(), releaseHighlights("<details>\n- not a highlight"))
        assertEquals(emptyList<String>(), releaseHighlights(""))
    }

    @Test fun onlyTheFileNamedAfterTheTagCounts() {
        fun release(vararg names: String) = JSONObject().put("body", JSONObject.NULL)
            .put("assets", JSONArray(names.map { JSONObject().put("name", it).put("size", 28_000_000) })).toString()
        assertEquals(28_000_000L, parseReleaseDetails(release("notes.txt", "moke-terminal-v0.3.0.apk"), "v0.3.0").packageBytes)
        for (other in listOf("moke-terminal-v0.3.0_migrate.apk", "moke-terminal-v0.2.6.apk", "app-release.apk")) {
            assertFalse(other, parseReleaseDetails(release(other), "v0.3.0").hasPackage)
        }
        val empty = parseReleaseDetails("""{"tag_name":"v0.3.0"}""", "v0.3.0")
        assertNull(empty.packageBytes)
        assertEquals(emptyList<String>(), empty.highlights)
    }
}
