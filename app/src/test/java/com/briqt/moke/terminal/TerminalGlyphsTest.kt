package com.briqt.moke.terminal

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.glyphBatch
import com.briqt.moke.ui.finishTerminalApplication
import com.termux.view.TerminalRenderer
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TerminalGlyphsTest {
    private val app = ApplicationProvider.getApplicationContext<MokeApplication>()

    @After fun finishApplication() = finishTerminalApplication()

    private suspend fun settle() {
        shadowOf(Looper.getMainLooper()).idle()
        yield()
    }

    private val renderer = TerminalRenderer(31, Typeface.MONOSPACE, 1.3f, 0.05f)
    private val height = renderer.fontLineSpacing
    private val width = renderer.fontWidth

    private fun render(text: String, painter: TerminalGlyphs, offset: Float = 0.5f): Bitmap = runBlocking {
        val image = Bitmap.createBitmap((12 * width).toInt() + 2, height * 5, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        canvas.drawColor(Color.BLACK)
        canvas.translate(offset, 0.5f)
        val sample = "\u001b[?25l\u001b[38;2;255;255;255;48;2;0;0;0m$text"
        val frames = LocalFrames.open(app, sample.encodeToByteArray(), 12, 4, ::settle)
        try {
            val frame = frames.until { LocalFrames.text(it, 0).isNotEmpty() }
            renderer.render(frame, canvas, painter)
            frame.close()
        } finally {
            frames.close()
            while (!app.kernelHost.idle) settle()
        }
        image
    }

    @Test(timeout = 60_000) fun curvedLegsMatchVerticalStrokesAtFractionalOrigins() {
        for (offset in listOf(0.25f, 0.5f, 0.75f)) {
            val image = render("█╭╮╭╮╭╮\r\n█││││││", TerminalGlyphs(), offset)
            fun scan(y: Int) = (width.toInt() + 2 until image.width).map { image.getPixel(it, y) }
            // Both samples lie on straight sections, away from the curve and join.
            val join = (0 until image.height).first { image.getPixel(2, it) == Color.WHITE } + height
            val straight = scan(join + 2)
            assertTrue(straight.count { it == Color.WHITE } >= 6)
            assertEquals(straight, scan(join - 3))
        }
    }

    @Test(timeout = 60_000) fun failedBatchesFallBackAndRetryWithoutPublishingPartialGeometry() {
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
