package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.SelectionCaps
import com.briqt.moke.core.uniffi.TextEntity
import com.briqt.moke.core.uniffi.TextAction
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalOutput
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectionFixtureTest {
    private val fixtures = listOf("listing", "changed-file", "revision", "traceback", "registry",
        "publish-help", "development", "punctuation", "margin", "signed-20", "signed-36", "signed-80",
        "markdown-link", "assigned-link", "colon-link", "angle-link", "quoted-link", "scheme-prefixes",
        "diagnostic", "bare-diagnostic", "absolute-diagnostic", "quoted-path", "home-path", "dot-path",
        "parent-path", "ambiguous-paths", "invalid-location", "complex-paths", "foreign-uri", "url-path")

    private fun read(name: String) = JSONObject(
        checkNotNull(javaClass.getResource("/smart-selection/$name.json")).readText(),
    )

    private val sink = object : TerminalOutput() {
        override fun write(data: ByteArray, offset: Int, count: Int) {}
        override fun titleChanged(oldTitle: String?, newTitle: String?) {}
        override fun onCopyTextToClipboard(text: String?) {}
        override fun onPasteTextFromClipboard() {}
        override fun onBell() {}
        override fun onColorsChanged() {}
    }

    private fun replay(data: JSONObject): TerminalEmulator {
        val height = data.getJSONArray("rows").length() + 2
        return TerminalEmulator(sink, data.getInt("columns"), height, 10, 20, 1000, null).also {
            val bytes = data.getString("stream").toByteArray()
            it.append(bytes, bytes.size)
        }
    }

    @Test fun replayMatchesAnnotatedGrid() {
        for (name in fixtures) {
            val data = read(name)
            val rows = data.getJSONArray("rows")
            val snapshot = replay(data).textSnapshot(0, 0).toCore("test", 1)
            assertNull(snapshot.explicitLinks)
            assertEquals(name, rows.length(), snapshot.rows.size)
            snapshot.rows.forEachIndexed { index, row ->
                assertEquals(name, rows.getString(index), if (row.wrapsNext) row.text else row.text.trimEnd())
                assertEquals(name, index, row.row)
                assertEquals(name, index < rows.length() - 1, row.wrapsNext)
                assertEquals(name, snapshot.columns, row.layout.indices.step(2).sumOf { row.layout[it].toInt() })
            }
        }
    }

    @Test fun onlyAnnotatedCellsOfferTheirExactTarget() {
        val caps = SelectionCaps(true, true, true)
        for (name in fixtures) {
            val data = read(name)
            val emulator = replay(data)
            val cols = data.getInt("columns")
            val cells = data.getJSONArray("rows").length() * cols
            for (point in 0 until cells) {
                val hit = checkNotNull(TerminalLinks.hit(emulator, point % cols, point / cols, "test", 1, caps))
                val expected = !data.isNull("target") && point in data.optInt("start") until data.optInt("end")
                if (expected) {
                    assertEquals(name, data.getString("target"), hit.url)
                    assertEquals(name, hit.url, hit.copyText)
                    val actions = when (data.getString("action")) {
                        "forward" -> listOf(TextAction.FORWARD_OPEN, TextAction.COPY_LINK)
                        // The host may be cut: copy only.
                        "copy" -> listOf(TextAction.COPY_LINK)
                        else -> listOf(TextAction.OPEN, TextAction.COPY_LINK)
                    }
                    assertEquals(name, actions, hit.actions)
                } else if (data.has("path") && point in data.getInt("start") until data.getInt("end")) {
                    val path = data.getString("path")
                    val absolute = path.startsWith('/')
                    assertEquals(name, if (absolute) TextEntity.ABSOLUTE_PATH else TextEntity.RELATIVE_PATH, hit.entity)
                    assertEquals(name, path, hit.path?.spelling)
                    assertEquals(name, data.optInt("line"), hit.path?.line?.toInt() ?: 0)
                    assertEquals(name, data.optInt("column"), hit.path?.column?.toInt() ?: 0)
                    assertEquals(name, data.optString("copy", path), hit.copyText)
                    val copy = listOf(TextAction.COPY)
                    assertEquals(name, if (absolute) listOf(TextAction.PREVIEW) + copy else copy, hit.actions)
                } else {
                    assertEquals(name, TextEntity.TEXT, hit.entity)
                    assertNull("$name at $point", hit.url)
                    val expectedTextActions = if (hit.copyText.all(Char::isWhitespace)) {
                        listOf(TextAction.PASTE)
                    } else {
                        listOf(TextAction.COPY, TextAction.PASTE)
                    }
                    assertEquals("$name at $point", expectedTextActions, hit.actions)
                }
            }
        }
    }

    @Test fun selectionMovesWithHistoryAndRejectsOverwrittenOrReboundText() {
        val emu = replay(read("registry"))
        val caps = SelectionCaps(true, true, true)
        fun feed(text: String) = text.toByteArray().let { emu.append(it, it.size) }
        fun ticket(row: Int) = ContentSelection(emu, 1, row,
            checkNotNull(TerminalLinks.hit(emu, 1, row, "session", 1, caps)), caps)
        val link = ticket(0)
        feed("\r\n".repeat(emu.mRows))
        assertEquals(true, link.refresh(emu, "session", 1, caps))
        assertEquals(-1, link.hit.spans.first().row)
        assertEquals(false, link.refresh(emu, "other", 1, caps))
        assertEquals(false, link.refresh(emu, "session", 2, caps))
        feed("\u001b[?1049h\u001b[?1049l")
        assertEquals(false, link.refresh(emu, "session", 1, caps))
        feed("\u001b[Hhttps://example.org/   ")
        val changed = ticket(0)
        feed("\rhttps://example.net/")
        assertEquals(false, changed.refresh(emu, "session", 1, caps))
    }

    private fun hardWrapFixtures() = checkNotNull(javaClass.getResource("/hard-wrap")).toURI()
        .let { java.io.File(it) }.listFiles { f -> f.name.endsWith(".json") }!!.sortedBy { it.name }

    /** Real shell, tmux (full width and split panes) and mosh captures: grid, wrap markers and every touch. */
    @Test fun capturedLongAddressesOpenOnlyTheirAnnotatedTargets() {
        val caps = SelectionCaps(true, true, true)
        val files = hardWrapFixtures()
        assertTrue(files.size >= 50)
        var inferred = 0
        for (file in files) {
            val name = file.name
            val data = JSONObject(file.readText())
            val cols = data.getInt("columns")
            val height = data.getInt("height")
            val emulator = TerminalEmulator(sink, cols, height, 10, 20, 1000, null)
            data.getString("stream").toByteArray().let { emulator.append(it, it.size) }
            val rows = data.getJSONArray("rows")
            val grid = checkNotNull(emulator.textSnapshot(0, 0)).grid.filter { it.row >= 0 }
            assertEquals(name, rows.length(), grid.size)
            grid.forEachIndexed { r, row ->
                assertEquals(name, rows.getString(r), if (row.wrapsNext) "W|${row.text}" else "-|${row.text.trimEnd()}")
            }
            val links = data.getJSONArray("links")
            // Touching these cells must offer the link; its spans are "cells".
            fun owner(row: Int, col: Int): JSONObject? = (0 until links.length()).map(links::getJSONObject).firstOrNull { link ->
                val cells = link.optJSONArray("touch") ?: link.getJSONArray("cells")
                (0 until cells.length()).any { i ->
                    val c = cells.getJSONArray(i)
                    c.getInt(0) == row && col >= c.getInt(1) && col < c.getInt(2)
                }
            }
            for (row in 0 until height) for (col in 0 until cols) {
                val hit = checkNotNull(TerminalLinks.hit(emulator, col, row, "test", 1, caps), { "$name $row,$col" })
                val link = owner(row, col)
                if (link == null) {
                    assertNull("$name at $row,$col", hit.url)
                    assertTrue(hit.candidates.isEmpty())
                    assertFalse(TextAction.OPEN in hit.actions || TextAction.FORWARD_OPEN in hit.actions)
                    continue
                }
                assertEquals("$name at $row,$col", link.getString("url"), hit.url)
                assertEquals(name, link.getBoolean("inferred"), hit.inferred)
                val candidates = link.getJSONArray("candidates").let { a -> List(a.length()) { a.getString(it) } }
                assertEquals(name, candidates, hit.candidates.map { it.url })
                assertEquals(name, link.optBoolean("may_be_cut", false), hit.mayBeCut)
                assertEquals(name, link.optBoolean("needs_confirm", false), hit.needsConfirm)
                val first = when (link.getString("action")) {
                    "forward" -> TextAction.FORWARD_OPEN
                    // The host or port may be cut: it can be copied, never opened.
                    "copy" -> TextAction.COPY_LINK
                    else -> TextAction.OPEN
                }
                assertEquals(name, first, hit.actions.first())
                assertFalse(first == TextAction.COPY_LINK && TextAction.OPEN in hit.actions)
                if (hit.inferred) inferred++
            }
        }
        assertTrue(inferred > 0)
    }
}
