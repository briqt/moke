package com.briqt.moke.terminal

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import com.briqt.moke.core.uniffi.VtFrameRequest
import com.briqt.moke.core.uniffi.VtSession
import com.briqt.moke.core.uniffi.VtSize
import com.briqt.moke.core.uniffi.glyphBatch
import com.termux.view.TerminalRenderer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TerminalGlyphsTest {
    private val renderer = TerminalRenderer(31, Typeface.MONOSPACE, 1.3f, 0.05f)
    private val height = renderer.fontLineSpacing
    private val width = renderer.fontWidth

    private fun render(text: String, painter: TerminalGlyphs, offset: Float = 0.5f): Bitmap {
        val image = Bitmap.createBitmap((12 * width).toInt() + 2, height * 5, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        canvas.drawColor(Color.BLACK)
        canvas.translate(offset, 0f)
        VtSession(VtSize(12, 4, 8, 16), 100).use { vt ->
            vt.feed(("\u001b[?25l\u001b[38;2;255;255;255;48;2;0;0;0m" + text).encodeToByteArray(), true)
            val frame = VtFrameReader().read(VtFrameRequest("pixels", 1, 1, 0, 0u, 0, 0, 0u), null, vt::framePart)
            vt.publishFrame(frame.stamp)
            renderer.render(frame, canvas, painter)
        }
        return image
    }

    @Test fun curvedLegsMatchVerticalStrokesAtFractionalOrigins() {
        for (options in listOf(0, 8)) for (offset in listOf(0.25f, 0.5f, 0.75f)) {
            val image = render("█╭╮╭╮╭╮\r\n█││││││", TerminalGlyphs(options), offset)
            fun scan(y: Int) = (width.toInt() + 2 until image.width).map { image.getPixel(it, y) }
            // Both samples lie on straight sections, away from the curve and join.
            val join = (0 until image.height).first { image.getPixel(2, it) == Color.WHITE } + height
            val straight = scan(join + 2)
            assertTrue(straight.count { it == Color.WHITE } >= 6)
            assertEquals(straight, scan(join - 3))
        }
    }

    @Test fun failedBatchesFallBackAndRetryWithoutPublishingPartialGeometry() {
        val batches = mutableListOf<List<Int>>()
        val painter = TerminalGlyphs { requests ->
            batches += requests.map { it.codepoint }
            when (batches.size) {
                1 -> error("Batch unavailable")
                2 -> glyphBatch(requests).dropLast(1).toByteArray()
                else -> glyphBatch(requests)
            }
        }
        val first = render("╭│", painter)
        assertTrue(first.sameAs(render("╭│", painter)))
        val recovered = render("╭│", painter)
        assertTrue(recovered.sameAs(render("╭│", painter)))
        assertTrue(recovered.sameAs(render("╭│", TerminalGlyphs())))
        assertEquals(List(3) { listOf(0x256d, 0x2502) }, batches)
    }
}
