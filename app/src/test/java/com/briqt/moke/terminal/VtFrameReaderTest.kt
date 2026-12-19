package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.VtFind
import com.briqt.moke.core.uniffi.VtFrameRequest
import com.briqt.moke.core.uniffi.VtSession
import com.briqt.moke.core.uniffi.VtSize
import com.termux.terminal.DrawSource
import org.junit.Assert.*
import org.junit.Test

class VtFrameReaderTest {
    private val reader = VtFrameReader()
    private val request = VtFrameRequest("owner", 1, 1, 0, 0u, 0, 0, 0u)

    @Test fun validatesWholeWindowBeforePublication() {
        VtSession(VtSize(16, 260, 8, 16), 512).use { vt ->
            val parts = mutableListOf<ByteArray>()
            val first = reader.read(request, null) { vt.framePart(it).also(parts::add) }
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
            vt.publishFrame(first.stamp)
            val delta = request.copy(baseId = first.stamp.frameId)
            val next = reader.read(delta, first, vt::framePart)
            assertSame(first.lines[1], next.lines[1])
            vt.publishFrame(next.stamp)
            val third = request.copy(baseId = next.stamp.frameId)
            assertThrows(IllegalArgumentException::class.java) {
                reader.read(third, next) { q -> vt.framePart(q).apply { this[row] = 1 } }
            }
            val full = reader.read(request, next, vt::framePart)
            assertNotSame(next.lines[0], full.lines[0])
            vt.publishFrame(full.stamp)
        }
    }

    @Test fun graphicsSplitByScalarAndFlagsKeepTheirTwoLogicalCells() {
        VtSession(VtSize(16, 4, 8, 16), 100).use { vt ->
            vt.feed("┌─┐██🬀🇨🇳🇯 ".encodeToByteArray(), true)
            val parts = mutableListOf<ByteArray>()
            val frame = reader.read(request, null) { vt.framePart(it).also(parts::add) }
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
            vt.publishFrame(frame.stamp)
            val search = vt.findText(frame.stamp, 1, VtFind.Start("🇨"))
            assertEquals(1, search.count.toInt())
            val hit = reader.read(request, null, vt::framePart)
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

    @Test fun preclusteredFlagsStaySingleClusters() {
        VtSession(VtSize(12, 3, 8, 16), 100).use { vt ->
            vt.feed("\u001b[?2027h🇨🇳🇯🇵".encodeToByteArray(), true)
            val frame = reader.read(request, null, vt::framePart)
            val row = frame.row(0)
            for (start in listOf(0, 4)) {
                assertEquals(2, row.clusterWidth(start))
                assertEquals(start + 4, row.clusterEnd(start))
            }
            frame.close()
        }
    }

    @Test fun privateSymbolsCanBorrowOnlyForSingleScalars() {
        VtSession(VtSize(16, 4, 8, 16), 100).use { vt ->
            vt.feed("─\u0301 \ue0d2 \ue0d4 \ue0d2X\ue0d4\u0301 ".encodeToByteArray(), true)
            val frame = reader.read(request, null, vt::framePart)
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
}
