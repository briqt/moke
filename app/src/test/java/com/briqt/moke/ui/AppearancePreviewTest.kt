package com.briqt.moke.ui

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import com.briqt.moke.MokeApplication
import com.briqt.moke.terminal.KernelScreen
import com.briqt.moke.terminal.PreviewTransport
import com.briqt.moke.terminal.TerminalController
import com.briqt.moke.terminal.VtFrame
import com.termux.terminal.DrawSource
import com.termux.terminal.TerminalColorScheme
import com.termux.terminal.TerminalColors
import com.termux.terminal.TerminalSession
import com.termux.view.TerminalView
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AppearancePreviewTest {
    private val saved = TerminalColors.COLOR_SCHEME.mDefaultColors.copyOf()

    @After fun finishApplication() {
        saved.copyInto(TerminalColors.COLOR_SCHEME.mDefaultColors)
        finishTerminalApplication()
    }

    private var detail: () -> String = { "" }
    private suspend fun until(label: String, condition: () -> Boolean) {
        val limit = System.nanoTime() + 20_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < limit) { label + ": " + detail() }
            shadowOf(Looper.getMainLooper()).idle()
            yield()
        }
    }

    /** Sixteen colors that differ from each other and from the default background. */
    private fun palette(base: Int) {
        val colors = TerminalColors.COLOR_SCHEME.mDefaultColors
        for (i in 0..15) colors[i] = 0xFF000000.toInt() or (base + i * 0x0A0B0C)
        colors[TerminalColorScheme.COLOR_INDEX_BACKGROUND] = 0xFF010203.toInt()
        colors[TerminalColorScheme.COLOR_INDEX_FOREGROUND] = 0xFFFEFDFC.toInt()
    }

    private fun backgrounds(frame: VtFrame, row: Int): List<Int> {
        val cells = IntArray(17) { -1 }
        frame.row(row).visitRuns(true, false, object : DrawSource.Sink {
            override fun gridAligned(text: CharArray, start: Int, count: Int, width: Int, flags: Int) = true
            override fun drawRun(row: DrawSource.Row, run: DrawSource.Run) {
                for (column in run.column() until run.column() + run.columns())
                    if (column < cells.size) cells[column] = run.background(false)
            }
        })
        frame.close()
        return cells.toList()
    }

    /** The drawn frame shows the sample's text and both bands in the current palette, in its own width. */
    private fun shown(screen: KernelScreen): Boolean {
        val frame = screen.drawn ?: return false
        if (frame.columns() != screen.columns || frame.firstRow() != 0) return false
        val lines = screen.visibleText(0).lines()
        if (lines.take(5) != listOf("user@moke:~/app\$ ls", "src  README.md  deploy.sh  笔记.md",
                "if x >= 0 && x != n { }  你好 0O1lI", "", "")) return false
        val colors = TerminalColors.COLOR_SCHEME.mDefaultColors
        val background = colors[TerminalColorScheme.COLOR_INDEX_BACKGROUND]
        fun band(first: Int) = listOf(background) + (first until first + 8).flatMap { listOf(colors[it], colors[it]) }
        return backgrounds(frame, 3) == band(0) && backgrounds(frame, 4) == band(8)
    }

    @Test(timeout = 60_000)
    fun previewRedrawsInEveryWidthAndFollowsPaletteAndCursor(): Unit = runBlocking {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val controller = TerminalController(activity)
        val view = TerminalView(activity, null)
        val preview = PreviewTransport(activity)
        val session = TerminalSession(preview, 200, controller, preview)
        val image = Bitmap.createBitmap(2400, 600, Bitmap.Config.ARGB_8888)
        fun draw() = view.draw(Canvas(image))
        palette(0x102030)
        try {
            controller.view = view
            view.setTerminalViewClient(controller)
            view.setTextSize(16)
            view.layout(0, 0, 2400, 600)
            view.attachSession(session)
            val screen = session.emulator as KernelScreen
            detail = {
                val frame = screen.drawn
                "columns ${screen.columns}, drawn ${frame?.columns()} from ${frame?.firstRow()}: ${screen.visibleText(0).lines().take(5)}"
            }
            until("sample drawn") { draw(); shown(screen) }
            assertEquals(DrawSource.BLOCK, screen.drawn!!.cursorShape())
            assertEquals(4 to 17, screen.drawn!!.cursorRow() to screen.drawn!!.cursorColumn())

            val columns = screen.columns
            view.setTextSize(24)
            until("sample drawn in the new width") { draw(); screen.columns != columns && shown(screen) }
            assertNotEquals(columns, screen.columns)

            palette(0x405060)
            screen.resetPalette()
            until("sample drawn in the new palette") { draw(); shown(screen) }

            controller.cursorStyle = DrawSource.UNDERLINE
            screen.setCursorStyle()
            until("new cursor shape drawn") { draw(); screen.drawn?.cursorShape() == DrawSource.UNDERLINE }
        } finally {
            session.dispose()
        }
    }
}
