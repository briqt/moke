package com.briqt.moke.terminal

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewGroup
import android.widget.FrameLayout
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.VtInput
import com.briqt.moke.ui.finishTerminalApplication
import com.termux.terminal.TerminalEngine
import com.termux.terminal.TerminalSession
import com.termux.view.TerminalView
import com.termux.view.textselection.TextSelectionCursorController
import com.termux.view.textselection.TextSelectionHandleView
import java.time.Duration
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h891dp-420dpi", application = MokeApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TerminalSearchRevealTest {
    @After fun finishApplication() = finishTerminalApplication()

    private class RecordingPreviewTransport(
        activity: Activity,
        sample: ByteArray,
    ) : PreviewTransport(activity, sample) {
        val mouseInputs = mutableListOf<VtInput.Mouse>()

        override fun send(input: VtInput, count: Int, token: ULong?, mode: Long) {
            if (input is VtInput.Mouse) mouseInputs += input
            super.send(input, count, token, mode)
        }
    }

    private suspend fun until(label: String, condition: () -> Boolean) {
        val limit = System.nanoTime() + 20_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < limit) { label }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
            yield()
        }
    }

    /** Vertical pixel range [minY..maxY] where the solid amber focus highlight was painted, or null. */
    private fun focusHighlightBand(bitmap: Bitmap): IntRange? {
        var minY = Int.MAX_VALUE
        var maxY = Int.MIN_VALUE
        for (y in 0 until bitmap.height) {
            for (x in 0 until bitmap.width) {
                if (bitmap.getPixel(x, y) == FOCUS_AMBER) {
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                    break
                }
            }
        }
        return if (minY <= maxY) minY..maxY else null
    }

    private fun dispatchTouchTap(container: ViewGroup, x: Float, y: Float) {
        val downTime = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0)
        val up = MotionEvent.obtain(downTime, downTime + 20, MotionEvent.ACTION_UP, x, y, 0)
        try {
            container.dispatchTouchEvent(down)
            container.dispatchTouchEvent(up)
        } finally {
            down.recycle()
            up.recycle()
        }
        // Let single-tap confirmation fire past double-tap timeout when needed.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350))
    }

    private fun dispatchMouseClick(container: ViewGroup, x: Float, y: Float) {
        val downTime = SystemClock.uptimeMillis()
        val prop = MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_MOUSE
        }
        val coords = MotionEvent.PointerCoords().apply {
            this.x = x
            this.y = y
        }
        val down = MotionEvent.obtain(
            downTime, downTime, MotionEvent.ACTION_DOWN, 1, arrayOf(prop), arrayOf(coords),
            0, MotionEvent.BUTTON_PRIMARY, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0,
        )
        val up = MotionEvent.obtain(
            downTime, downTime + 20, MotionEvent.ACTION_UP, 1, arrayOf(prop), arrayOf(coords),
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0,
        )
        try {
            container.dispatchTouchEvent(down)
            container.dispatchTouchEvent(up)
        } finally {
            down.recycle()
            up.recycle()
        }
    }

    private fun dispatchDragUp(container: ViewGroup, x: Float, startY: Float, totalDy: Float, steps: Int = 8) {
        val downTime = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, startY, 0)
        container.dispatchTouchEvent(down)
        down.recycle()
        for (i in 1..steps) {
            val y = startY - totalDy * i / steps
            val move = MotionEvent.obtain(downTime, downTime + i * 16L, MotionEvent.ACTION_MOVE, x, y, 0)
            container.dispatchTouchEvent(move)
            move.recycle()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        }
        val up = MotionEvent.obtain(
            downTime, downTime + (steps + 1) * 16L, MotionEvent.ACTION_UP, x, startY - totalDy, 0,
        )
        container.dispatchTouchEvent(up)
        up.recycle()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32))
    }

    private fun setupHost(
        activity: Activity,
        controller: TerminalController,
        width: Int,
        height: Int,
        textSizePx: Int,
    ): Pair<FrameLayout, TerminalView> {
        val container = FrameLayout(activity)
        val view = TerminalView(activity, null)
        controller.view = view
        view.setTerminalViewClient(controller)
        view.setBackgroundColor(Color.BLACK)
        view.setTextSize(textSizePx)
        view.isFocusableInTouchMode = true
        container.addView(
            view,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        activity.setContentView(container, FrameLayout.LayoutParams(width, height))
        container.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(width, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(height, android.view.View.MeasureSpec.EXACTLY),
        )
        container.layout(0, 0, width, height)
        return container to view
    }

    private fun findTextSizeForLineHeight(activity: Activity, targetLineHeight: Int): Int {
        val probe = TerminalView(activity, null)
        for (px in 12..80) {
            probe.setTextSize(px)
            if (probe.mRenderer.fontLineSpacing == targetLineHeight) return px
        }
        error("No text size yielded lineHeight=$targetLineHeight")
    }

    @Test(timeout = 60_000)
    fun oldestAndMiddleMatchesTranslateViewBelowOverlayAndClearOnScrollOrClose(): Unit = runBlocking {
        val window = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = window.get()
        val controller = TerminalController(activity)
        val density = activity.resources.displayMetrics.density
        val (container, view) = setupHost(activity, controller, 1080, 1000, Math.round(11.5f * density))
        val payload = buildString {
            append("https://oldest.example.test oldest_1")
            for (i in 2..500) append("\r\nline_$i")
        }.toByteArray()
        val terminal = PreviewTransport(activity, payload)
        val session = TerminalSession(terminal, 2000, controller, terminal)
        val bitmap = Bitmap.createBitmap(1080, 1000, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        fun draw() {
            bitmap.eraseColor(Color.BLACK)
            container.draw(canvas)
        }
        var current = 0
        var total = 0
        var tappedUrl: String? = null
        controller.onLinkTapped = { selection -> tappedUrl = selection.hit.url }
        view.mokeSearchListener = TerminalView.MokeSearchListener { cur, tot ->
            current = cur
            total = tot
        }
        try {
            window.windowFocusChanged(true)
            view.attachSession(session)
            val screen = session.emulator as KernelScreen
            until("500 lines drawn") {
                draw()
                screen.screen.activeTranscriptRows > 100 && screen.visibleText(0).contains("line_500")
            }
            val history = screen.screen.activeTranscriptRows
            val rowsBefore = screen.rows
            val colsBefore = screen.columns
            val overlayPx = Math.round(84f * density)
            view.setMokeSearchTopOverlayPx(overlayPx)

            // 1) Normal middle match centers below the search bar overlay with zero view translation.
            val midLabel = "line_${500 - history / 2}"
            view.setMokeSearchQuery(midLabel)
            var midBand: IntRange? = null
            until("middle match rendered") {
                draw()
                midBand = focusHighlightBand(bitmap)
                current == 1 && total == 1 && midBand != null
            }
            val middle = checkNotNull(midBand)
            assertEquals(0f, view.translationY, 0.01f)
            assertTrue("middle match top ${middle.first} must clear search bar $overlayPx", middle.first >= overlayPx)
            assertTrue("middle match bottom ${middle.last} must fit in view ${bitmap.height}", middle.last < bitmap.height)
            assertTrue("middle match should scroll into history", view.topRow < 0 && view.topRow > -history)

            // 2) Oldest match at the very first line of scrollback history (-history) translates view below bar.
            view.setMokeSearchQuery("1")
            until("all matches for 1 found") {
                draw()
                total > 50 && current == total
            }
            assertEquals(0f, view.translationY, 0.01f)
            view.findMokeSearchNext() // wraps from newest (N/N) to oldest (1/N) at -history
            var oldestBand: IntRange? = null
            until("oldest match rendered at top of history") {
                draw()
                val drawn = screen.drawn
                if (drawn != null && drawn.firstRow() == -history && drawn.searchFocusRow() == -history) {
                    val band = checkNotNull(focusHighlightBand(bitmap))
                    assertTrue("first draw of -history frame must already clear overlay $overlayPx, got ${band.first}",
                        band.first >= overlayPx)
                    oldestBand = band
                }
                current == 1 && view.topRow == -history && oldestBand != null
            }
            val oldest = checkNotNull(oldestBand)
            assertTrue("view should translate down for top history match", view.translationY > 0f)
            assertTrue("oldest match top ${oldest.first} must clear search bar $overlayPx", oldest.first >= overlayPx)
            assertTrue("oldest match bottom ${oldest.last} must fit in view ${bitmap.height}", oldest.last < bitmap.height)

            // Dispatching a real tap through the parent container hits the URL on the shifted first history row.
            tappedUrl = null
            val tapX = view.mRenderer.fontWidth * 5f
            val tapY = (oldest.first + oldest.last) / 2f
            dispatchTouchTap(container, tapX, tapY)
            until("link tap on shifted oldest row recognized") {
                draw()
                tappedUrl != null
            }
            assertEquals("https://oldest.example.test", tappedUrl)

            // 3) Host-measured taller search bar pushes the view further down.
            val tallerOverlayPx = Math.round(104f * density)
            view.setMokeSearchTopOverlayPx(tallerOverlayPx)
            draw()
            val shifted = checkNotNull(focusHighlightBand(bitmap))
            assertTrue("oldest match top ${shifted.first} must clear taller overlay $tallerOverlayPx",
                shifted.first >= tallerOverlayPx)
            assertTrue("oldest match bottom ${shifted.last} must fit in view ${bitmap.height}",
                shifted.last < bitmap.height)
            assertEquals(-history, view.topRow)

            // 4) User dragging down scrolls off history top smoothly and resets translationY to 0.
            dispatchDragUp(container, 400f, 600f, 180f)
            until("user scroll down resets translation") {
                draw()
                (view.topRow > -history || view.viewportFraction() > 0f) && view.translationY == 0f
            }
            assertEquals(0f, view.translationY, 0.01f)

            // 5) Returning to oldest match shifts again; stepping away keeps the old frame shifted until the new
            // frame installs; closing search resets translationY immediately.
            view.findMokeSearchPrev() // back to N/N
            until("wrapped to newest") { draw(); current == total && screen.drawn?.firstRow() == 0 }
            view.findMokeSearchNext() // back to 1/N at -history
            until("oldest shifted again") {
                draw()
                current == 1 && view.topRow == -history && screen.drawn?.firstRow() == -history &&
                    screen.drawn?.searchFocusRow() == -history
            }
            assertTrue("re-entering oldest match must shift view", view.translationY > 0f)
            val shiftBeforeLeave = view.translationY
            view.findMokeSearchPrev() // leave -history back to newest (0): old frame must never jump up before swap
            until("left oldest without single-frame mismatch") {
                draw()
                val drawn = screen.drawn
                if (drawn != null && drawn.firstRow() == -history) {
                    assertEquals(
                        "old -history frame must stay shifted until swapped (focus=${drawn.searchFocusRow()})",
                        shiftBeforeLeave,
                        view.translationY,
                        0.01f,
                    )
                    if (drawn.searchFocusRow() == -history) {
                        val band = checkNotNull(focusHighlightBand(bitmap))
                        assertTrue("old -history frame must stay clear of overlay until swapped", band.first >= overlayPx)
                    }
                } else if (drawn != null && drawn.firstRow() == 0) {
                    assertEquals(0f, view.translationY, 0.01f)
                }
                current == total && drawn?.firstRow() == 0
            }
            // Jump once more to oldest and close search: translationY must reset immediately.
            view.findMokeSearchNext()
            until("oldest shifted before close") {
                draw()
                current == 1 && view.topRow == -history && screen.drawn?.firstRow() == -history &&
                    screen.drawn?.searchFocusRow() == -history
            }
            assertTrue(view.translationY > 0f)
            view.setMokeSearchTopOverlayPx(0)
            view.clearMokeSearch()
            assertEquals(0f, view.translationY, 0.01f)
            assertEquals(rowsBefore, screen.rows)
            assertEquals(colsBefore, screen.columns)
        } finally {
            session.finishIfRunning()
            bitmap.recycle()
            window.destroy()
        }
    }

    @Test(timeout = 60_000)
    fun zeroHistoryFirstRowTranslatesBelowOverlayAndResetsOnLastRowAndResize(): Unit = runBlocking {
        val window = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = window.get()
        val controller = TerminalController(activity)
        val density = activity.resources.displayMetrics.density
        val textSizePx = Math.round(11.5f * density)
        val (container, view) = setupHost(activity, controller, 1080, 1000, textSizePx)
        val lineHeight = view.mRenderer.fontLineSpacing
        val gridTop = view.getPointY(0)
        val expectedRows = (1000 - gridTop) / lineHeight
        val lines = buildString {
            append("\u001b[3J\u001b[2J\u001b[H")
            append("TOP_NEEDLE https://first.example.test")
            for (i in 1 until expectedRows - 1) append("\r\nline $i")
            append("\r\nBOT_NEEDLE")
        }.toByteArray()
        val terminal = PreviewTransport(activity, lines)
        val session = TerminalSession(terminal, 2000, controller, terminal)
        val bitmap = Bitmap.createBitmap(1080, 1000, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        fun draw() {
            bitmap.eraseColor(Color.BLACK)
            container.draw(canvas)
        }
        var current = 0
        var total = 0
        var tappedUrl: String? = null
        controller.onLinkTapped = { selection -> tappedUrl = selection.hit.url }
        view.mokeSearchListener = TerminalView.MokeSearchListener { cur, tot ->
            current = cur
            total = tot
        }
        try {
            window.windowFocusChanged(true)
            view.attachSession(session)
            val screen = session.emulator as KernelScreen
            until("screen drawn") {
                draw()
                screen.visibleText(0).contains("BOT_NEEDLE")
            }
            assertEquals(0, screen.screen.activeTranscriptRows)
            assertEquals(expectedRows, screen.rows)
            val colsBefore = screen.columns
            val overlayPx = Math.round(84f * density)
            view.setMokeSearchTopOverlayPx(overlayPx)

            view.setMokeSearchQuery("NEEDLE")
            until("bottom match on actual last row focused") {
                draw()
                total == 2 && current == 2 && focusHighlightBand(bitmap) != null
            }
            assertEquals(0f, view.translationY, 0.01f)
            val initialBot = checkNotNull(focusHighlightBand(bitmap))
            assertTrue("last row match must fit in view", initialBot.first >= overlayPx && initialBot.last < bitmap.height)

            // Jump to row 0 (TOP_NEEDLE): view translates down so row 0 clears overlayPx.
            val beforePrevFrame = checkNotNull(screen.drawn).stamp.frameId
            view.findMokeSearchPrev()
            var topBand: IntRange? = null
            until("top row match rendered below search bar") {
                draw()
                topBand = focusHighlightBand(bitmap)
                current == 1 && (screen.drawn?.stamp?.frameId ?: 0L) > beforePrevFrame && topBand != null
            }
            val top = checkNotNull(topBand)
            assertEquals(0, view.topRow)
            assertTrue("view must translate down for row 0 match", view.translationY > 0f)
            assertTrue("row 0 match top ${top.first} must clear search bar $overlayPx", top.first >= overlayPx)
            assertTrue("row 0 match bottom ${top.last} must fit in view ${bitmap.height}", top.last < bitmap.height)

            // Tapping the URL on shifted row 0 through parent dispatch hits the right row.
            tappedUrl = null
            dispatchTouchTap(container, view.mRenderer.fontWidth * 15f, (top.first + top.last) / 2f)
            until("link tap on shifted row 0 recognized") {
                draw()
                tappedUrl != null
            }
            assertEquals("https://first.example.test", tappedUrl)

            // Width-only resize preserves translation so row 0 stays clear of the find bar.
            container.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(900, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(1000, android.view.View.MeasureSpec.EXACTLY),
            )
            container.layout(0, 0, 900, 1000)
            var resizedBand: IntRange? = null
            until("resized frame preserves row 0 focus") {
                draw()
                if (screen.columns < colsBefore && screen.drawn?.columns() == screen.columns &&
                    screen.drawn?.searchFocusRow() == 0) {
                    resizedBand = focusHighlightBand(bitmap)
                }
                resizedBand != null
            }
            assertTrue("width resize must preserve row 0 translation", view.translationY > 0f)
            assertTrue("resized row 0 must clear overlay $overlayPx", checkNotNull(resizedBand).first >= overlayPx)
            assertEquals(expectedRows, screen.rows)

            // Jumping back to actual last row (BOT_NEEDLE) resets translationY to 0 and keeps last row unclipped.
            val beforeNextFrame = checkNotNull(screen.drawn).stamp.frameId
            view.findMokeSearchNext()
            var returnedBand: IntRange? = null
            until("last row match visible again with zero shift") {
                draw()
                returnedBand = focusHighlightBand(bitmap)
                current == 2 && (screen.drawn?.stamp?.frameId ?: 0L) > beforeNextFrame &&
                    view.translationY == 0f && returnedBand != null
            }
            val returned = checkNotNull(returnedBand)
            assertEquals(0f, view.translationY, 0.01f)
            assertTrue("last row match must remain unclipped",
                returned.first >= overlayPx && returned.last < bitmap.height &&
                    (returned.last - returned.first + 1) >= lineHeight - 2)
            assertEquals(expectedRows, screen.rows)
        } finally {
            session.finishIfRunning()
            bitmap.recycle()
            window.destroy()
        }
    }

    @Test(timeout = 60_000)
    fun mouseTrackingClicksInShiftedViewReportCorrectRows(): Unit = runBlocking {
        val window = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = window.get()
        val controller = TerminalController(activity)
        val density = activity.resources.displayMetrics.density
        val (container, view) = setupHost(activity, controller, 1080, 1000, Math.round(11.5f * density))
        val payload = "\u001b[3J\u001b[2J\u001b[H\u001b[?1000h\u001b[?1006hTOP_MOUSE\r\nrow2\r\nROW3_MOUSE".toByteArray()
        val terminal = RecordingPreviewTransport(activity, payload)
        val session = TerminalSession(terminal, 2000, controller, terminal)
        val bitmap = Bitmap.createBitmap(1080, 1000, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        fun draw() {
            bitmap.eraseColor(Color.BLACK)
            container.draw(canvas)
        }
        try {
            window.windowFocusChanged(true)
            view.attachSession(session)
            val screen = session.emulator as KernelScreen
            until("mouse tracking screen drawn") {
                draw()
                screen.isMouseTrackingActive && screen.visibleText(0).contains("TOP_MOUSE")
            }
            val rowsBefore = screen.rows
            val colsBefore = screen.columns
            val lineHeight = view.mRenderer.fontLineSpacing
            val overlayPx = Math.round(84f * density)
            view.setMokeSearchTopOverlayPx(overlayPx)
            view.setMokeSearchQuery("TOP_MOUSE")
            var band: IntRange? = null
            until("mouse-tracking match rendered") {
                draw()
                band = focusHighlightBand(bitmap)
                band != null
            }
            val topBand = checkNotNull(band)
            assertTrue("view should translate down for row 0 match", view.translationY > 0f)
            assertTrue("top match top ${topBand.first} must clear overlay $overlayPx", topBand.first >= overlayPx)

            // Touch tap on shifted row 0 -> 1-based row 1.
            terminal.mouseInputs.clear()
            val tapX = view.mRenderer.fontWidth * 2.5f
            dispatchTouchTap(container, tapX, (topBand.first + topBand.last) / 2f)
            assertTrue("expected mouse press and release", terminal.mouseInputs.size >= 2)
            assertEquals(1, terminal.mouseInputs[0].y)
            assertEquals(true, terminal.mouseInputs[0].pressed)
            assertEquals(1, terminal.mouseInputs[1].y)
            assertEquals(false, terminal.mouseInputs[1].pressed)

            // Touch tap on shifted visual row 2 (ROW3_MOUSE) -> 1-based row 3.
            terminal.mouseInputs.clear()
            val row2ParentY = view.translationY + view.getPointY(2) + lineHeight / 2f
            dispatchTouchTap(container, tapX, row2ParentY)
            assertTrue("expected mouse press and release for row 3", terminal.mouseInputs.size >= 2)
            assertEquals(3, terminal.mouseInputs[0].y)
            assertEquals(3, terminal.mouseInputs[1].y)

            // Physical mouse click on shifted row 0 -> 1-based row 1.
            terminal.mouseInputs.clear()
            dispatchMouseClick(container, tapX, (topBand.first + topBand.last) / 2f)
            assertTrue("expected physical mouse press and release", terminal.mouseInputs.size >= 2)
            assertEquals(1, terminal.mouseInputs[0].y)
            assertEquals(true, terminal.mouseInputs[0].pressed)
            assertEquals(1, terminal.mouseInputs[1].y)
            assertEquals(false, terminal.mouseInputs[1].pressed)

            view.setMokeSearchTopOverlayPx(0)
            view.clearMokeSearch()
            assertEquals(0f, view.translationY, 0.01f)
            assertEquals(rowsBefore, screen.rows)
            assertEquals(colsBefore, screen.columns)
        } finally {
            session.finishIfRunning()
            bitmap.recycle()
            window.destroy()
        }
    }

    @Test(timeout = 60_000)
    fun shortWindowKeepsMatchCompletelyVisibleByExactPixels(): Unit = runBlocking {
        val window = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = window.get()
        val controller = TerminalController(activity)
        val lineHeight = 36
        val viewHeight = 258
        val overlayPx = 221
        val textSizePx = findTextSizeForLineHeight(activity, lineHeight)
        val (container, view) = setupHost(activity, controller, 1080, viewHeight, textSizePx)
        val payload = buildString {
            append("SHORT_FIRST")
            for (i in 2..100) append("\r\nshort_row_$i")
        }.toByteArray()
        val terminal = PreviewTransport(activity, payload)
        val session = TerminalSession(terminal, 2000, controller, terminal)
        val bitmap = Bitmap.createBitmap(1080, viewHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        fun draw() {
            bitmap.eraseColor(Color.BLACK)
            container.draw(canvas)
        }
        try {
            window.windowFocusChanged(true)
            view.attachSession(session)
            val screen = session.emulator as KernelScreen
            until("short window drawn") {
                draw()
                screen.screen.activeTranscriptRows > 50 && screen.visibleText(0).contains("short_row_100")
            }
            val rowsBefore = screen.rows
            val colsBefore = screen.columns
            assertEquals(lineHeight, view.mRenderer.fontLineSpacing)
            assertEquals(viewHeight, view.height)
            view.setMokeSearchTopOverlayPx(overlayPx)

            // 1) History-top match in 258px window with 221px overlay (exact 37px free band for 36px row).
            view.setMokeSearchQuery("SHORT_FIRST")
            var topBand: IntRange? = null
            until("short window oldest match rendered") {
                draw()
                topBand = focusHighlightBand(bitmap)
                topBand != null
            }
            val oldest = checkNotNull(topBand)
            assertTrue("view should translate down for short-window top match", view.translationY > 0f)
            assertTrue("oldest top ${oldest.first} must clear $overlayPx", oldest.first >= overlayPx)
            assertTrue("oldest bottom ${oldest.last} must fit in $viewHeight", oldest.last < viewHeight)
            assertTrue("oldest row must be fully visible, got ${oldest.last - oldest.first + 1}px",
                oldest.last - oldest.first + 1 >= lineHeight - 2)

            // 2) Middle-of-history match in 258px window also clears 221px and fits inside 258px with 0 shift.
            val previousPaused = ShadowChoreographer.isPaused()
            val previousDelay = ShadowChoreographer.getFrameDelay()
            ShadowChoreographer.setPaused(true)
            ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
            try {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
                draw()
                val history = screen.screen.activeTranscriptRows
                val shiftBeforeSwitch = view.translationY
                view.setMokeSearchQuery("short_row_50")
                var midBand: IntRange? = null
                until("short window middle match rendered") {
                    shadowOf(Looper.getMainLooper()).idle()
                    draw()
                    val drawn = screen.drawn
                    if (drawn != null && drawn.firstRow() == -history) {
                        assertEquals(
                            "old -history frame must not jump up on query change (focus=${drawn.searchFocusRow()})",
                            shiftBeforeSwitch,
                            view.translationY,
                            0.01f,
                        )
                    }
                    midBand = focusHighlightBand(bitmap)
                    drawn?.firstRow()?.let { it > -history } == true && midBand != null
                }
                val mid = checkNotNull(midBand)
                assertEquals(0f, view.translationY, 0.01f)
                assertTrue("middle top ${mid.first} must clear $overlayPx", mid.first >= overlayPx)
                assertTrue("middle bottom ${mid.last} must fit in $viewHeight", mid.last < viewHeight)
                assertTrue("middle row must be fully visible, got ${mid.last - mid.first + 1}px",
                    mid.last - mid.first + 1 >= lineHeight - 2)
            } finally {
                ShadowChoreographer.setPaused(previousPaused)
                ShadowChoreographer.setFrameDelay(previousDelay)
            }

            view.setMokeSearchTopOverlayPx(0)
            view.clearMokeSearch()
            assertEquals(0f, view.translationY, 0.01f)
            assertEquals(rowsBefore, screen.rows)
            assertEquals(colsBefore, screen.columns)
        } finally {
            session.finishIfRunning()
            bitmap.recycle()
            window.destroy()
        }
    }

    @Test(timeout = 60_000)
    fun dragSelectionToShiftedBottomEdgeReachesNewFrameBottomWithoutFollowUpMove(): Unit = runBlocking {
        val window = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = window.get()
        val controller = TerminalController(activity)
        val viewHeight = 1000
        val lineHeight = 36
        val overlayPx = 221
        val textSizePx = findTextSizeForLineHeight(activity, lineHeight)
        val (container, view) = setupHost(activity, controller, 1080, viewHeight, textSizePx)
        val payload = buildString {
            append("OLDEST")
            for (i in 2..500) append("\r\nline_$i")
        }.toByteArray()
        val terminal = PreviewTransport(activity, payload)
        val session = TerminalSession(terminal, 2000, controller, terminal)
        val bitmap = Bitmap.createBitmap(1080, viewHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        fun draw() {
            bitmap.eraseColor(Color.BLACK)
            container.draw(canvas)
        }
        fun cursors(): TextSelectionCursorController =
            TerminalView::class.java.getDeclaredMethod("getTextSelectionCursorController")
                .apply { isAccessible = true }.invoke(view) as TextSelectionCursorController
        fun endHandle(ctrl: TextSelectionCursorController): TextSelectionHandleView =
            TextSelectionCursorController::class.java.getDeclaredField("mEndHandle")
                .apply { isAccessible = true }.get(ctrl) as TextSelectionHandleView
        try {
            window.windowFocusChanged(true)
            view.attachSession(session)
            val screen = session.emulator as KernelScreen
            until("500 lines drawn") {
                draw()
                screen.screen.activeTranscriptRows == 500 - screen.rows && screen.visibleText(0).contains("line_500")
            }
            val gridTop = view.getPointY(0)
            val history = screen.screen.activeTranscriptRows
            assertEquals(lineHeight, view.mRenderer.fontLineSpacing)
            assertEquals(9, gridTop)
            assertEquals(473, history)

            view.setMokeSearchTopOverlayPx(overlayPx)
            view.setMokeSearchQuery("OLDEST")
            until("oldest row shifted at history top") {
                draw()
                val drawn = screen.drawn
                drawn != null && drawn.firstRow() == -history && drawn.searchFocusRow() == -history &&
                    view.translationY > 0f
            }
            assertEquals(212f, view.translationY, 0.01f)

            // Long-press the first row (-473) to enter selection mode.
            val downTime = SystemClock.uptimeMillis()
            val pressX = view.mRenderer.fontWidth * 2f
            val pressY = gridTop + lineHeight / 2f
            val press = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, pressX, pressY, 0)
            press.source = InputDevice.SOURCE_TOUCHSCREEN
            try {
                assertTrue(controller.onLongPress(press))
            } finally {
                press.recycle()
            }
            until("selection handles active on first row") {
                draw()
                view.isSelectingText && cursors().isActive && screen.drawn?.selectionId() != 0L
            }
            val initialRevision = checkNotNull(screen.held).revision

            // Drag the end handle once to the visible canvas bottom (local y = 1000 - 212 = 788), then stop moving.
            val localBottomY = Math.round(viewHeight - view.translationY)
            assertEquals(788, localBottomY)
            cursors().updatePosition(endHandle(cursors()), Math.round(view.mRenderer.fontWidth * 3f), localBottomY)
            assertEquals(-history + 1, view.topRow)
            val gesturesAfterMove = screen.gestures

            until("scrolled frame drawn and follow-up drag settled without another MOVE") {
                draw()
                val drawn = screen.drawn
                val held = screen.held
                drawn != null && held != null &&
                    drawn.firstRow() == -history + 1 &&
                    view.translationY == 0f &&
                    screen.gestures > gesturesAfterMove &&
                    held.revision >= initialRevision + 2 &&
                    drawn.selectionId() == held.id &&
                    drawn.selectionRevision() == held.revision
            }
            val settled = checkNotNull(screen.drawn)
            assertEquals(0f, view.translationY, 0.01f)
            val expectedEndRow = view.frameRowAt(settled, viewHeight.toFloat())
                .coerceIn(settled.firstRow(), settled.firstRow() + settled.rowCount() - 1)
            assertEquals(-446, expectedEndRow)
            assertEquals(expectedEndRow, settled.selectionEndRow())
        } finally {
            session.finishIfRunning()
            bitmap.recycle()
            window.destroy()
        }
    }

    @Test(timeout = 60_000)
    fun changingQueryFromHistoryTopToOrdinaryHistoryNeverJumpsOldFrameUp(): Unit = runBlocking {
        val window = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = window.get()
        val controller = TerminalController(activity)
        val viewHeight = 1000
        val lineHeight = 36
        val overlayPx = 221
        val textSizePx = findTextSizeForLineHeight(activity, lineHeight)
        val (container, view) = setupHost(activity, controller, 1080, viewHeight, textSizePx)
        val payload = buildString {
            append("OLDEST")
            for (i in 2..500) append("\r\nline_$i")
        }.toByteArray()
        val terminal = PreviewTransport(activity, payload)
        val session = TerminalSession(terminal, 2000, controller, terminal)
        val bitmap = Bitmap.createBitmap(1080, viewHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        fun draw() {
            bitmap.eraseColor(Color.BLACK)
            container.draw(canvas)
        }
        var current = 0
        var total = 0
        view.mokeSearchListener = TerminalView.MokeSearchListener { cur, tot ->
            current = cur
            total = tot
        }
        val previousPaused = ShadowChoreographer.isPaused()
        val previousFrameDelay = ShadowChoreographer.getFrameDelay()
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        try {
            window.windowFocusChanged(true)
            view.attachSession(session)
            val screen = session.emulator as KernelScreen
            until("500 lines drawn") {
                draw()
                screen.screen.activeTranscriptRows == 500 - screen.rows && screen.visibleText(0).contains("line_500")
            }
            val history = screen.screen.activeTranscriptRows
            assertEquals(473, history)
            view.setMokeSearchTopOverlayPx(overlayPx)

            view.setMokeSearchQuery("OLDEST")
            until("OLDEST rendered at history top with shift") {
                draw()
                val drawn = screen.drawn
                drawn != null && drawn.firstRow() == -history && drawn.searchFocusRow() == -history &&
                    view.translationY > 0f && current == 1 && total == 1
            }
            val initialShift = view.translationY
            assertEquals(212f, initialShift, 0.01f)
            // Let OLDEST's pacing callback complete so a new request runs without waiting on the old frame's vsync.
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
            draw()

            // Switch query from history-top match to an ordinary-history match: step in 16 ms frames and verify
            // every draw showing the old -history first row keeps its shift until the target frame swaps in.
            val targetFocusRow = -history + 249
            val frames = mutableListOf<Triple<Int, Int, Float>>()
            view.setMokeSearchQuery("line_250")
            val limit = System.nanoTime() + 20_000_000_000L
            var targetBand: IntRange? = null
            while (true) {
                check(System.nanoTime() < limit) {
                    "target frame for line_250 not reached; observed=$frames"
                }
                shadowOf(Looper.getMainLooper()).idle()
                draw()
                val drawn = screen.drawn
                if (drawn != null) {
                    val sample = Triple(drawn.firstRow(), drawn.searchFocusRow(), view.translationY)
                    if (frames.lastOrNull() != sample) frames += sample
                    if (drawn.firstRow() == -history) {
                        assertEquals(
                            "old -history frame jumped up before target frame swapped in; observed=$frames",
                            initialShift,
                            view.translationY,
                            0.01f,
                        )
                    } else if (drawn.searchFocusRow() == targetFocusRow) {
                        targetBand = focusHighlightBand(bitmap)
                        if (targetBand != null && current == 1 && total == 1) break
                    }
                }
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
                yield()
            }
            val settled = checkNotNull(screen.drawn)
            assertEquals(0f, view.translationY, 0.01f)
            assertTrue("target frame must leave history top, got ${settled.firstRow()}", settled.firstRow() > -history)
            assertEquals(targetFocusRow, settled.searchFocusRow())
            val band = checkNotNull(targetBand)
            assertTrue("target highlight top ${band.first} must clear $overlayPx", band.first >= overlayPx)
            assertTrue("target highlight bottom ${band.last} must fit in $viewHeight", band.last < viewHeight)
        } finally {
            ShadowChoreographer.setPaused(previousPaused)
            ShadowChoreographer.setFrameDelay(previousFrameDelay)
            session.finishIfRunning()
            bitmap.recycle()
            window.destroy()
        }
    }

    @Test(timeout = 60_000)
    fun synchronousSearchResultPreservesWaitDropAndRescanRules(): Unit = runBlocking {
        val window = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = window.get()
        val controller = TerminalController(activity)
        val viewHeight = 1000
        val lineHeight = 36
        val overlayPx = 221
        val textSizePx = findTextSizeForLineHeight(activity, lineHeight)
        val (container, view) = setupHost(activity, controller, 1080, viewHeight, textSizePx)
        val payload = buildString {
            append("OLDEST")
            for (i in 2..500) append("\r\nline_$i")
        }.toByteArray()
        val terminal = PreviewTransport(activity, payload)
        val session = TerminalSession(terminal, 2000, controller, terminal)
        val bitmap = Bitmap.createBitmap(1080, viewHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        fun draw() {
            bitmap.eraseColor(Color.BLACK)
            container.draw(canvas)
        }
        var current = 0
        var total = 0
        view.mokeSearchListener = TerminalView.MokeSearchListener { cur, tot ->
            current = cur
            total = tot
        }
        try {
            window.windowFocusChanged(true)
            view.attachSession(session)
            val screen = session.emulator as KernelScreen
            until("500 lines drawn") {
                draw()
                screen.screen.activeTranscriptRows == 500 - screen.rows && screen.visibleText(0).contains("line_500")
            }
            val history = screen.screen.activeTranscriptRows
            view.setMokeSearchTopOverlayPx(overlayPx)

            // 1) Ordinary rescan on an already-shown query must not pull the viewport back to the focused match.
            view.setMokeSearchQuery("line_250")
            until("initial line_250 revealed") {
                draw()
                current == 1 && total == 1 && view.topRow < -100
            }
            view.setTopRow(0)
            until("scrolled back to bottom") { draw(); screen.drawn?.firstRow() == 0 }
            val activeSearchField = TerminalView::class.java.getDeclaredField("mMokeSearchResult").apply {
                isAccessible = true
            }
            val activeSearch = checkNotNull(activeSearchField.get(view) as TerminalEngine.Search)
            assertTrue(view.onSearchResult(activeSearch))
            assertEquals("ordinary rescan must not chase focus", 0, view.topRow)

            // 2) A WAIT target is not revealed prematurely, is dropped if invalidated (GONE), and later rescans
            // do not chase focus; a stale Search instance is ignored.
            class StubSearch(
                var done: Boolean,
                var countValue: Int,
                var focusValue: Int,
                var targetObj: Any?,
                var placementValue: Int,
                var rowValue: Int,
            ) : TerminalEngine.Search {
                override fun screen() = screen.screen
                override fun shift() = screen.screen.historyShift
                override fun generation() = screen.screen.historyGeneration
                override fun count() = countValue
                override fun complete() = done
                override fun focus() = focusValue
                override fun step(forward: Boolean) = -1
                override fun target(match: Int) = if (match == focusValue) targetObj else null
                override fun placement(target: Any?) = if (target === targetObj) placementValue else TerminalEngine.Search.GONE
                override fun row(target: Any?) = rowValue
            }
            val pendingField = TerminalView::class.java.getDeclaredField("mMokeSearchPending").apply {
                isAccessible = true
            }
            val followField = TerminalView::class.java.getDeclaredField("mSearchFollow").apply {
                isAccessible = true
            }
            val follow = followField.get(view)
            val startMethod = follow.javaClass.getDeclaredMethod("start").apply { isAccessible = true }

            val stale = StubSearch(true, 1, 0, "stale", TerminalEngine.Search.PLACE, -history)
            assertFalse("untracked Search instance must be rejected", view.onSearchResult(stale))
            assertEquals(0, view.topRow)

            // Simulate a new query whose first pass lands in WAIT, then gets invalidated (GONE), then rescans to PLACE.
            val waitTarget = Any()
            val waiting = StubSearch(true, 2, 1, waitTarget, TerminalEngine.Search.WAIT, -history)
            startMethod.invoke(follow)
            pendingField.set(view, waiting)
            activeSearchField.set(view, null)
            assertTrue(view.onSearchResult(waiting))
            assertEquals("WAIT target must not move viewport", 0, view.topRow)
            assertEquals(2, current)
            assertEquals(2, total)

            // Target becomes GONE (screen changed/scrolled out) and rescan later finds a PLACEable match: stays at 0.
            waiting.placementValue = TerminalEngine.Search.GONE
            assertTrue(view.onSearchResult(waiting))
            assertEquals("GONE target must be dropped without scrolling", 0, view.topRow)
            waiting.targetObj = Any()
            waiting.placementValue = TerminalEngine.Search.PLACE
            waiting.countValue = 3
            waiting.focusValue = 2
            assertTrue(view.onSearchResult(waiting))
            assertEquals("rescan after dropped WAIT must not chase focus", 0, view.topRow)
            assertEquals(3, current)
            assertEquals(3, total)

            // Simulate a new query whose WAIT target later becomes PLACE: revealed once.
            val readyTarget = Any()
            val deferred = StubSearch(true, 1, 0, readyTarget, TerminalEngine.Search.WAIT, -history + 249)
            startMethod.invoke(follow)
            pendingField.set(view, deferred)
            activeSearchField.set(view, null)
            assertTrue(view.onSearchResult(deferred))
            assertEquals(0, view.topRow)
            deferred.placementValue = TerminalEngine.Search.PLACE
            assertTrue(view.onSearchResult(deferred))
            assertTrue("WAIT target must reveal once projection catches up", view.topRow < -100)
        } finally {
            session.finishIfRunning()
            bitmap.recycle()
            window.destroy()
        }
    }

    companion object {
        private const val FOCUS_AMBER = 0xffe8a92b.toInt()
    }
}
