package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.VtFrameRequest
import com.briqt.moke.core.uniffi.VtSession
import com.briqt.moke.core.uniffi.VtSize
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
            val row = 1209 + request.sessionId.length + 4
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
}
