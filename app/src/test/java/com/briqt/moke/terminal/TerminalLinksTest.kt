package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.SelectionCaps
import com.briqt.moke.core.uniffi.TextEntity
import com.briqt.moke.core.uniffi.VtEvidence
import com.briqt.moke.core.uniffi.VtFrameRequest
import com.briqt.moke.core.uniffi.VtOverlay
import com.briqt.moke.core.uniffi.VtPoint
import com.briqt.moke.core.uniffi.VtSession
import com.briqt.moke.core.uniffi.VtSize
import com.termux.terminal.TerminalOutput
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalLinksTest {
    private val engines = mutableListOf<VtEngine>()

    @After fun closeEngines() = engines.forEach { it.close() }

    private fun urlAt(emu: VtEngine, col: Int, row: Int): String? =
        TerminalLinks.hit(emu, col, row, emu.session, 1, SelectionCaps(true, true, false))?.url

    private fun urlAt(text: String, index: Int): String? {
        val col = emulator(text.length * 2 + 2, 3, text.take(index)).cursorCol
        val emu = emulator(text.length * 2 + 2, 3, text)
        return urlAt(emu, col, 0)
    }

    @Test
    fun `a selected word follows scrolling and is lost when overwritten or the screen changes`() {
        VtSession(VtSize(20, 5, 8, 16), 100).use { vt ->
            val reader = VtFrameReader()
            fun frame(top: Int) = reader.read(VtFrameRequest("owner", 1, 1, top, 0u, 0, 0, 0u), null, vt::framePart)
                .also { vt.publishFrame(it.stamp) }
            fun word(frame: VtFrame, row: Int) = checkNotNull(vt.recognizeAt(frame.stamp, VtPoint(row, 5),
                SelectionCaps(false, false, false), VtEvidence(emptyList(), null)).hit)
            vt.feed("one\r\ntwo words\r\nthree\r\nfour\r\n".encodeToByteArray(), true)
            val first = frame(0)
            val selected = word(first, 1)
            assertEquals(TextEntity.TEXT, selected.entity)
            // The overlay repaints the word on later frames; only its cells and their neighbors count.
            vt.updateOverlay(first.stamp, VtOverlay.Select(VtPoint(1, 4), VtPoint(1, 8)))
            vt.feed("five\r\nsix".encodeToByteArray(), true)
            val scrolled = frame(-1)
            val delta = scrolled.stamp.shift - first.stamp.shift
            assertEquals(1L, delta)
            val moved = (followHit(selected, first, scrolled) as HitFollow.Same).hit
            val fresh = word(scrolled, 0)
            assertTrue(selected.sameTarget(fresh, delta))
            assertEquals(fresh.spans, moved.spans)
            assertEquals(fresh.stamp, moved.stamp)

            vt.feed("\u001b[1;5HWORDS".encodeToByteArray(), true)
            val overwritten = frame(-1)
            assertEquals(0L, (followHit(moved, scrolled, overwritten) as HitFollow.Recheck).delta)
            assertFalse(moved.sameTarget(word(overwritten, 0), 0))

            vt.feed("\u001b[?1049h".encodeToByteArray(), true)
            assertSame(HitFollow.Lost, followHit(moved, scrolled, frame(0)))
        }
    }

    // ---------- 文本层 ----------

    @Test
    fun `finds the link covering the index and nothing outside it`() {
        val text = "see https://example.com/docs for details"
        assertEquals("https://example.com/docs", urlAt(text, text.indexOf("example")))
        assertEquals("https://example.com/docs", urlAt(text, text.indexOf("https")))
        assertNull(urlAt(text, 0))
        assertNull(urlAt(text, text.indexOf("for")))
    }

    @Test
    fun `trailing punctuation is not part of the link`() {
        assertEquals("https://a.com/x", urlAt("go to https://a.com/x.", 8))
        assertEquals("https://a.com/x", urlAt("(https://a.com/x)", 3))
        // 链接内部配对的括号要保留。
        assertEquals("https://en.wikipedia.org/wiki/Foo_(bar)", urlAt("https://en.wikipedia.org/wiki/Foo_(bar)", 3))
        // 紧跟中文标点（全角句号、逗号）。
        assertEquals("http://localhost:5173/", urlAt("打开 http://localhost:5173/。然后", 5))
        assertEquals("https://a.com", urlAt("https://a.com，下一个", 2))
    }

    @Test
    fun `only http and https`() {
        assertNull(urlAt("ftp://a.com/file", 3))
        assertNull(urlAt("file:///etc/hosts", 3))
    }

    private fun emulator(cols: Int, rows: Int, text: String): VtEngine {
        val out = object : TerminalOutput() {
            override fun write(data: ByteArray, offset: Int, count: Int) {}
            override fun titleChanged(oldTitle: String?, newTitle: String?) {}
            override fun onCopyTextToClipboard(text: String?) {}
            override fun onPasteTextFromClipboard() {}
            override fun onBell() {}
            override fun onColorsChanged() {}
        }
        return VtEngine.open(out, cols, rows, 10, 20, rows * 2, null).also {
            engines += it
            it.viewport(1, 0, 0f)
            val b = text.toByteArray(Charsets.UTF_8)
            it.append(b, b.size)
        }
    }

    @Test
    fun `soft-wrapped link is joined back`() {
        // 20 列：链接从第 0 行第 4 列开始，折到第 1、2 行。
        val url = "https://example.com/a/very/long/path"
        val emu = emulator(20, 5, "go: $url \r\nnext")
        assertEquals(url, urlAt(emu, 6, 0))
        assertEquals(url, urlAt(emu, 3, 1))   // 点在折行后的那一段
        assertNull(urlAt(emu, 1, 3))          // 下一行的 "next"
    }

    @Test
    fun `wrapped url at several widths stays whole and has no newline`() {
        val url = "https://github.com/briqt/moke/releases/tag/v0.1.21-rc.5"
        for (cols in listOf(20, 30, 40, 48, 55, 56, 80)) {
            val emu = emulator(cols, 12, "see $url done\r\n")
            val hit = urlAt(emu, 4, 0)
            assertEquals("cols=$cols", url, hit)
            assertFalse("cols=$cols", hit!!.contains('\n'))
            // 点折行后的第一列，也要拿到整段。
            if (url.length + 4 > cols) {
                assertEquals("cols=$cols second row", url, urlAt(emu, 0, 1))
            }
        }
    }

    @Test
    fun `resizing a wide line into a wrap still returns the whole url`() {
        val url = "https://github.com/briqt/moke/releases/tag/v0.1.21-rc.5"
        val emu = emulator(80, 8, "see $url done\r\n")
        assertEquals(url, urlAt(emu, 4, 0))
        emu.resize(36, 10, 10, 20)
        assertEquals(url, urlAt(emu, 4, 0))
        assertEquals(url, urlAt(emu, 0, 1))
    }

    @Test
    fun `a full line followed by a real newline and a shell prompt ends there`() {
        val url = "https://github.com/briqt/moke/releases/tag/v0.1.21-rc.5"
        val cols = url.length
        val emu = emulator(cols, 6, url + "\r\n" + "dev@1fce01469ebe:~$ next\r\n")
        assertFalse(emu.screen.getLineWrap(0))
        // The prompt starts a line of its own, so the address is not joined to it.
        assertEquals(url, urlAt(emu, 0, 0))
        assertNull(urlAt(emu, 0, 1))
    }

    @Test
    fun `a visibly attached shell prompt rejects the candidate`() {
        val url = "https://github.com/briqt/moke/releases/tag/v0.1.21-rc.5"
        val prompt = "dev@1fce01469ebe:~$"
        val emu = emulator(60, 8, url + prompt + " \r\n")
        val hit = urlAt(emu, 0, 0)
        assertNull(hit)
    }

    @Test
    fun `a long signed link spanning many rows stays whole from either end`() {
        val url = "https://example.com/download?sig=" + "a".repeat(1400)
        for (cols in listOf(30, 60, 80)) {
            val rows = url.length / cols + 3
            val emu = emulator(cols, rows, url + "\r\n")
            val lastRow = (url.length - 1) / cols
            assertEquals("cols=$cols first row", url, urlAt(emu, 0, 0))
            assertEquals("cols=$cols last row", url, urlAt(emu, 0, lastRow))
        }
    }

    @Test
    fun `a real newline inside a url truncates at that newline`() {
        val emu = emulator(80, 6, "https://github.com/briqt/moke/\r\nreleases/tag/v0.1.21-rc.5\r\n")
        assertEquals("https://github.com/briqt/moke/", urlAt(emu, 4, 0))
        assertNull(urlAt(emu, 0, 1))
    }

    @Test
    fun `wide CJK characters before the link do not shift the hit position`() {
        // "中文" 占 4 列：链接从第 5 列开始。按"一列一字符"算的实现会在这里错位。
        val emu = emulator(40, 3, "中文 http://localhost:5173/ ok")
        assertEquals("http://localhost:5173/", urlAt(emu, 5, 0))
        assertEquals("http://localhost:5173/", urlAt(emu, 26, 0))
        assertNull(urlAt(emu, 4, 0))   // 链接前的空格
        assertNull(urlAt(emu, 29, 0))  // 链接后的 "ok"
    }

    @Test
    fun `tapping blank space is not a hit`() {
        val emu = emulator(40, 3, "https://a.com")
        assertNull(urlAt(emu, 30, 0))
        assertNull(urlAt(emu, 0, 2))
    }

    @Test fun widePrefixAndLinkSurviveReflow() {
        val url = "https://example.org/a/long/path"
        val engine = emulator(64, 6, "中文 $url ")
        engine.resize(16, 6, 10, 20)
        assertNull(urlAt(engine, 4, 0))
        assertEquals(url, urlAt(engine, 5, 0))
        assertEquals(url, urlAt(engine, 0, 1))
    }

    @Test fun selectionMovesWithHistoryAndRejectsOverwriteOrRebinding() {
        val caps = SelectionCaps(true, true, true)
        val engine = emulator(36, 3, "https://example.org/")
        fun feed(text: String) = text.encodeToByteArray().let { engine.append(it, it.size) }
        fun ticket() = ContentSelection(engine, 1, 0,
            checkNotNull(TerminalLinks.hit(engine, 1, 0, engine.session, 1, caps)), caps)
        val link = ticket()
        feed("\r\n".repeat(engine.rows))
        engine.viewport(1, -1, 0f)
        assertTrue(link.refresh(engine, engine.session, 1, caps))
        assertEquals(-1, link.hit.spans.first().row)
        assertFalse(link.refresh(engine, "other", 1, caps))
        assertFalse(link.refresh(engine, engine.session, 2, caps))
        feed("\u001b[?1049h\u001b[?1049l")
        assertFalse(link.refresh(engine, engine.session, 1, caps))
        feed("\u001b[Hhttps://example.org/   ")
        engine.viewport(1, 0, 0f)
        val changed = ticket()
        feed("\rhttps://example.net/")
        assertFalse(changed.refresh(engine, engine.session, 1, caps))
    }

    @Test fun capturedStreamsProduceTheAnnotatedGridAndCrossRowTargets() {
        for (name in listOf("selfwrap-45", "adv-box-wrap")) {
            val resource = requireNotNull(javaClass.getResource("/hard-wrap/$name.json"))
            val data = JSONObject(resource.readText())
            val engine = emulator(data.getInt("columns"), data.getInt("height"), data.getString("stream"))
            val rows = data.getJSONArray("rows")
            val frame = checkNotNull(engine.frame(1, 0, 0f, -1, -1, -1, -1, null, null)) as VtFrame
            engine.publishFrame(frame)
            frame.use {
                assertEquals(rows.length(), it.lines.size)
                for ((y, line) in it.lines.withIndex()) {
                    val text = String(line.bytes, ROW_HEADER, line.units * 2, Charsets.UTF_16LE)
                    val actual = if (it.row(y).wraps()) "W|$text" else "-|${text.trimEnd()}"
                    assertEquals("$name row $y", rows.getString(y), actual)
                }
            }
            val link = data.getJSONArray("links").getJSONObject(0)
            val spans = link.optJSONArray("touch") ?: link.getJSONArray("cells")
            for (i in 0 until spans.length()) {
                val span = spans.getJSONArray(i)
                assertEquals(name, link.getString("url"), urlAt(engine, span.getInt(1), span.getInt(0)))
            }
        }
    }
}
