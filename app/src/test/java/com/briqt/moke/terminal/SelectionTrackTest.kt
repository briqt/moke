package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.VtFrameRequest
import com.briqt.moke.core.uniffi.VtOverlay
import com.briqt.moke.core.uniffi.VtPoint
import com.briqt.moke.core.uniffi.VtSession
import com.briqt.moke.core.uniffi.VtSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectionTrackTest {
    private fun at(frame: VtFrame) = frame.stamp.let { Basis(it.shift, it.historyGeneration, it.screenEpoch, it.layoutEpoch, it.alternate) }

    @Test fun `a selection keeps its text through scrolling and is withdrawn once its cells are overwritten`() {
        VtSession(VtSize(20, 5, 8, 16), 100).use { vt ->
            val reader = VtFrameReader()
            fun frame(top: Int) = reader.read(VtFrameRequest("owner", 1, 1, top, 0u, 0, 0, 0u), null, vt::framePart)
                .also { vt.publishFrame(it.stamp) }
            vt.feed("one\r\ntwo words\r\nthree\r\nfour\r\n".encodeToByteArray(), true)
            val drawn = frame(0)
            val track = SelectionTrack()
            val word = Region(1, 1, 4, 8, null, false, at(drawn))
            assertTrue(track.want(word, drawn, drawn))
            assertTrue(track.due())
            vt.updateOverlay(drawn.stamp, VtOverlay.Select(VtPoint(1, 4), VtPoint(1, 8)))
            track.applied(track.desired())
            assertSame(word, track.needsText(drawn))
            track.read(word, "words", drawn)

            // Confirmed after scrolling but not drawn yet: the proven text is there without another read.
            vt.feed("five\r\nsix".encodeToByteArray(), true)
            val scrolled = frame(-1)
            assertTrue(track.publish(drawn, scrolled))
            val moved = checkNotNull(word.moved(at(scrolled)))
            assertTrue(track.want(moved, drawn, scrolled))
            assertFalse(track.due())
            assertNull(track.needsText(scrolled))
            assertEquals("words", track.text(moved))

            // The same width written over it in place: withdrawn, and the overlay still has to be cleared.
            vt.feed("\u001b[1;5HXYZab".encodeToByteArray(), true)
            val overwritten = frame(-1)
            assertFalse(track.publish(scrolled, overwritten))
            assertNull(track.desired())
            assertEquals("", track.text(moved))
            assertTrue(track.due())
            // Made on the drawn frame while the confirmed one already changed those cells: never offered.
            val fresh = SelectionTrack()
            assertFalse(fresh.want(Region(0, 0, 4, 8, null, false, at(overwritten)), scrolled, overwritten))
            assertTrue(fresh.want(Region(1, 1, 0, 4, null, false, at(overwritten)), scrolled, overwritten))

            // An update the session refused as stale leaves the old overlay to clear.
            track.applied(track.desired())
            val line = Region(1, 1, 0, 4, null, false, at(overwritten))
            assertTrue(track.want(line, overwritten, overwritten))
            track.applied(line)
            assertTrue(track.want(line.copy(x2 = 2), overwritten, overwritten))
            assertTrue(track.want(null, overwritten, overwritten))
            assertSame(line, track.held)
            assertTrue(track.due())
        }
    }
}
