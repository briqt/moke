package com.briqt.moke.terminal

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.VtFind
import com.briqt.moke.ui.finishTerminalApplication
import com.termux.view.DrawSource
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Frame parts come from a preview terminal that no view binds, so this test owns every request. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class)
class VtFrameReaderTest {
    private val reader = VtFrameReader()
    private val app = ApplicationProvider.getApplicationContext<MokeApplication>()

    @After fun finishApplication() = finishTerminalApplication()

    private suspend fun settle() {
        shadowOf(Looper.getMainLooper()).idle()
        yield()
    }

    private fun frames(sample: String, columns: Int, rows: Int, test: suspend LocalFrames.() -> Unit) = runBlocking {
        val frames = LocalFrames.open(app, sample.encodeToByteArray(), columns, rows, ::settle)
        try {
            frames.test()
        } finally {
            frames.close()
        }
    }

    @Test(timeout = 60_000) fun validatesWholeWindowBeforePublication() = frames("", 16, 260) {
        until { true }.close()
        val request = request()
        run {
            val parts = mutableListOf<ByteArray>()
            val first = reader.read(request, null) { handle.framePart(it).also(parts::add) }
            assertEquals(2, parts.size)
            fun reject(index: Int, damage: (ByteArray) -> ByteArray) {
                assertThrows(IllegalArgumentException::class.java) {
                    reader.read(request, null) { q ->
                        val bytes = parts[q.part.toInt()]
                        if (q.part.toInt() == index) damage(bytes.clone()) else bytes
                    }
                }
            }
            reject(0) { it.apply { this[0] = 0 } }
            reject(0) { it.copyOf(it.size - 1) }
            reject(1) { it.apply { this[16] = 1 } }
            reject(1) { it.apply { this[200] = 0x55 } }
            // First row after VTF1 header and its length. Corrupt counts and a UTF-16 unit.
            val row = FRAME_HEADER + request.sessionId.length + 4
            reject(0) { it.apply { this[row + 4] = 0x7f } }
            reject(0) { it.apply { this[row + 22] = 0xd8.toByte() } }
            handle.confirm(first.stamp)
            val delta = request.copy(baseId = first.stamp.frameId)
            val next = reader.read(delta, first) { handle.framePart(it) }
            assertSame(first.lines[1], next.lines[1])
            handle.confirm(next.stamp)
            val third = request.copy(baseId = next.stamp.frameId)
            val damaged = runCatching { reader.read(third, next) { q -> handle.framePart(q).apply { this[row] = 1 } } }
            assertTrue(damaged.exceptionOrNull() is IllegalArgumentException)
            val full = reader.read(request, next) { handle.framePart(it) }
            assertNotSame(next.lines[0], full.lines[0])
            handle.confirm(full.stamp)
        }
    }

    @Test(timeout = 60_000) fun graphicsSplitByScalarAndFlagsKeepTheirTwoLogicalCells() = frames("┌─┐██🬀🇨🇳🇯 ", 16, 4) {
        until { LocalFrames.text(it, 0).isNotEmpty() }.close()
        val request = request()
        run {
            val parts = mutableListOf<ByteArray>()
            val frame = reader.read(request, null) { handle.framePart(it).also(parts::add) }
            val row = frame.row(0)
            for (phase in listOf(true, false)) {
                val runs = mutableListOf<Pair<Int, Int>>()
                val pairs = mutableListOf<Int>()
                row.visitRuns(false, phase, object : DrawSource.Sink {
                    override fun gridAligned(t: CharArray, start: Int, count: Int, cols: Int, flags: Int) = true
                    override fun drawRun(row: DrawSource.Row, run: DrawSource.Run) {
                        if (run.primitive() == DrawSource.GLYPH) runs += run.glyphCodePoint() to run.columns()
                        if (run.flagPair()) {
                            pairs += run.column()
                            assertEquals(2, run.columns())
                            assertEquals(1, row.clusterWidth(run.start()))
                            assertEquals(0, run.borrowMask())
                        }
                    }
                })
                assertEquals(listOf(0x250c to 1, 0x2500 to 1, 0x2510 to 1, 0x2588 to 2, 0x1fb00 to 1), runs)
                assertEquals(listOf(6), pairs)
            }
            val first = FRAME_HEADER + request.sessionId.length + 4 + frame.lines.first().clusters
            frame.close()
            handle.confirm(frame.stamp)
            val search = handle.search(frame.stamp.binding, 1, VtFind.Start("🇨"))
            assertEquals(1, search.count.toInt())
            val hit = reader.read(request, null) { handle.framePart(it) }
            val line = hit.lines[0]
            assertEquals(0, line.bytes.u8(line.clusters + 6 * CLUSTER_BYTES + 13) and FLAG_START)
            hit.close()
            fun reject(index: Int, field: Int, value: Int) {
                val corrupt = parts.single().clone()
                corrupt[first + index * CLUSTER_BYTES + field] = value.toByte()
                assertThrows(IllegalArgumentException::class.java) { reader.read(request, null) { corrupt } }
            }
            // Without a gesture-held selection the record is all zero, and nothing else is accepted.
            assertEquals(0L, frame.selectionId())
            val record = FRAME_HEADER - SELECTION_RECORD + request.sessionId.length
            for (offset in listOf(0, 8, 16, 17, 29)) {
                val corrupt = parts.single().clone()
                corrupt[record + offset] = 1
                assertThrows(IllegalArgumentException::class.java) { reader.read(request, null) { corrupt } }
            }
            reject(0, 13, SYMBOL_FLAG)
            reject(1, 14, 7)
            reject(2, 15, 1)
            reject(5, 16, 1)
            reject(6, 13, 16)
            reject(7, 13, FLAG_START or SYMBOL_FLAG)
            reject(8, 13, FLAG_START or SYMBOL_FLAG)
        }
    }

    @Test(timeout = 60_000) fun theRowThatEndsAProgramGoesWithItsScreenUnlessTheHostDropsItFirst() =
        frames("> \r\nstatus\r\n\u001b[2A", 16, 6) {
            until { LocalFrames.text(it, 1).isNotEmpty() }.close()
            val request = request()
            val part = handle.framePart(request)
            val flags = FRAME_HEADER + request.sessionId.length - SELECTION_RECORD - 259 * 4 - 1
            for ((flag, first) in listOf(0 to 1, 32 to 0)) {
                val bytes = part.clone().also { it[flags] = (it[flags].toInt() or flag).toByte() }
                val frame = reader.read(request, null) { bytes }
                frame.fit(2, null, 0f)
                assertEquals(first, frame.firstRow())
                frame.close()
            }
            // Bit 4 is always there, and the last two are not in use.
            for (value in listOf(32, 16 or 64, 16 or 128)) {
                val bytes = part.clone().also { it[flags] = value.toByte() }
                assertThrows(IllegalArgumentException::class.java) { reader.read(request, null) { bytes } }
            }
        }

    @Test(timeout = 60_000) fun aRowMayBeDrawnWithCellsItsTextDoesNotHave() = frames("ab", 8, 2) {
        until { LocalFrames.text(it, 0).isNotEmpty() }.close()
        val request = request()
        val part = handle.framePart(request)
        val at = FRAME_HEADER + request.sessionId.length
        val size = part.i32(at)
        fun le(n: Int) = ByteArray(4) { (n shr (8 * it)).toByte() }
        fun frame(flags: Int, tail: ByteArray): ByteArray {
            val row = part.copyOfRange(at + 4, at + 4 + size) + tail
            row[0] = (row[0].toInt() or flags).toByte()
            val bytes = part.copyOf(at) + le(row.size) + row + part.copyOfRange(at + 4 + size, part.size)
            return bytes.also { le(it.size).copyInto(it, 4) }
        }
        val frame = reader.read(request, null) { frame(4, "a".toByteArray(Charsets.UTF_16LE)) }
        assertEquals("ab", LocalFrames.text(frame, 0).trimEnd())
        assertEquals(listOf("a", ""), frame.lines.map { it.text() })
        frame.close()
        val empty = reader.read(request, null) { frame(4, ByteArray(0)) }
        assertEquals("", empty.lines[0].text())
        empty.close()
        val pair = reader.read(request, null) { frame(4, byteArrayOf(0x3d, 0xd8.toByte(), 0, 0xde.toByte())) }
        assertEquals("\uD83D\uDE00", pair.lines[0].text())
        pair.close()
        val high = byteArrayOf(0, 0xd8.toByte())
        val low = byteArrayOf(0, 0xdc.toByte())
        for ((flags, tail) in listOf(0 to ByteArray(2), 4 to ByteArray(1), 8 to ByteArray(0), 4 to high, 4 to low, 4 to high + high + low)) {
            assertThrows(IllegalArgumentException::class.java) { reader.read(request, null) { frame(flags, tail) } }
        }
    }

    @Test(timeout = 60_000) fun preclusteredFlagsStaySingleClusters() = frames("\u001b[?2027h🇨🇳🇯🇵", 12, 3) {
        run {
            val frame = until { LocalFrames.text(it, 0).isNotEmpty() }
            val row = frame.row(0)
            for (start in listOf(0, 4)) {
                assertEquals(2, row.clusterWidth(start))
                assertEquals(start + 4, row.clusterEnd(start))
            }
            frame.close()
        }
    }

    @Test(timeout = 60_000) fun privateSymbolsCanBorrowOnlyForSingleScalars() = frames("─\u0301 \ue0d2 \ue0d4 \ue0d2X\ue0d4\u0301 ", 16, 4) {
        run {
            val frame = until { LocalFrames.text(it, 0).isNotEmpty() }
            val candidates = mutableListOf<Pair<Int, Int>>()
            frame.row(0).visitRuns(false, true, object : DrawSource.Sink {
                override fun gridAligned(t: CharArray, start: Int, count: Int, cols: Int, flags: Int) = true
                override fun drawRun(row: DrawSource.Row, run: DrawSource.Run) {
                    assertEquals(DrawSource.TEXT, run.primitive())
                    if (run.isolatedSymbol()) candidates += row.text()[run.start()].code to run.borrowMask()
                    else assertEquals(0, run.borrowMask())
                }
            })
            assertEquals(listOf(0xe0d2 to 3, 0xe0d4 to 3, 0xe0d2 to 0), candidates)
            frame.close()
        }
    }

    @Test(timeout = 60_000) fun searchFocusRowTracksFreshAndReusedLines() = frames("alpha\r\nbeta\r\nTARGET\r\ndelta", 16, 4) {
        until { LocalFrames.text(it, 2) == "TARGET" }.close()
        val request = request()
        val plain = reader.read(request, null) { handle.framePart(it) }
        assertEquals(Int.MIN_VALUE, plain.searchFocusRow())
        handle.confirm(plain.stamp)
        plain.close()

        val found = handle.search(plain.stamp.binding, 1, VtFind.Start("TARGET"))
        assertEquals(1, found.count.toInt())
        val full = reader.read(request, null) { handle.framePart(it) }
        assertEquals(2, full.searchFocusRow())
        assertTrue(full.lines[2].hasFocus)
        handle.confirm(full.stamp)
        full.close()

        val delta = reader.read(request.copy(baseId = full.stamp.frameId), full) { handle.framePart(it) }
        assertSame(full.lines[2], delta.lines[2])
        assertEquals(2, delta.searchFocusRow())
        handle.confirm(delta.stamp)
        delta.close()

        handle.search(plain.stamp.binding, 2, VtFind.Clear)
        val cleared = reader.read(request, null) { handle.framePart(it) }
        assertEquals(Int.MIN_VALUE, cleared.searchFocusRow())
        cleared.close()
    }
}
