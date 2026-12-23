package com.briqt.moke.terminal

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.termux.view.ScrollMotion
import com.termux.view.TerminalView
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Real Android gesture detectors and production session/controller callbacks, without an Activity, over a kernel
 * Telnet session to a loopback peer. The view is laid out but not window-attached. Remote-scroll tests explicitly
 * pump its pending production frame; input is read on the wire up to a marker sent after it. These tests do not
 * claim to exercise window lifecycle or system IME.
 */
@RunWith(AndroidJUnit4::class)
class TerminalScrollGestureTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var fixture: Fixture

    private lateinit var telnet: LoopbackTelnet

    @Before
    fun setUp() {
        telnet = LoopbackTelnet.open()
        onMain { fixture = Fixture(instrumentation.targetContext, telnet.ts) }
        telnet.take()
    }

    @After
    fun tearDown() {
        if (::fixture.isInitialized) onMain {
            fixture.view.mokeCancelScroll()
            fixture.view.setTerminalCursorBlinkerState(false, false)
            fixture.controller.onKeyboardRequest = null
            fixture.controller.onFontSizeSp = null
            fixture.controller.view = null
        }
        if (::telnet.isInitialized) telnet.close()
    }

    @Test
    fun mouseTrackingTapSendsExactlyOneClickAndRequestsKeyboard() {
        output("\u001b[?1000h\u001b[?1006h")

        touches(*tap().toTypedArray())
        assertClickCount(1)
        awaitTapConfirmation()

        assertClickCount(0, keyboard = 1)
    }

    @Test
    fun mouseTrackingDoubleTapSendsTwoClicksAndRequestsKeyboardForEachTap() {
        output("\u001b[?1000h\u001b[?1006h")
        val steps = tap() + tap(startMs = 110)

        touches(*steps.toTypedArray())
        assertClickCount(2)
        awaitTapConfirmation()

        assertClickCount(0, keyboard = 2)
    }

    @Test
    fun normalShellTapRequestsKeyboardWithoutSendingInput() {
        touches(*tap().toTypedArray())
        awaitTapConfirmation()
        assertEquals("Showing the keyboard must not type into the shell", "", telnet.take())
        onMain { assertEquals(1, fixture.keyboardRequests) }
    }

    @Test
    fun mouseTrackingTapDoesNotAlsoOpenALink() {
        val url = "https://example.com/path"
        val links = CopyOnWriteArrayList<String?>()
        onMain {
            fixture.controller.onContentAction = { _, _, _ -> }
            fixture.controller.onLinkTapped = { links += it.hit.url }
        }
        // tap() targets zero-based row 4 and column 3, inside the link.
        output("\u001b[5;1H$url\u001b[?1000h\u001b[?1006h")
        drawnRow(4, url)
        touches(*tap().toTypedArray())
        awaitTapConfirmation()
        assertClickCount(1)
        onMain { assertEquals("The program owns its mouse click even over URL-shaped text", 0, links.size) }

        // Without mouse tracking the same tap opens the link, sends nothing and leaves the keyboard alone.
        output("\u001b[?1000l\u001b[?1006l")
        drawnRow(4, url)
        touches(*tap().toTypedArray())
        telnet.await("link tapped") { links.isNotEmpty() }
        awaitTapConfirmation()
        assertEquals(listOf<String?>(url), links.toList())
        assertEquals("A link tap sends no input", "", telnet.take())
        onMain { assertEquals("A link tap does not raise the keyboard", 1, fixture.keyboardRequests) }
    }

    @Test
    fun physicalMouseClickDoesNotRequestTheSoftKeyboard() {
        output("\u001b[?1000h\u001b[?1006h")
        onMain {
            val now = SystemClock.uptimeMillis()
            val pointer = arrayOf(MotionEvent.PointerProperties().apply {
                id = 0
                toolType = MotionEvent.TOOL_TYPE_MOUSE
            })
            val point = arrayOf(MotionEvent.PointerCoords().apply {
                x = fixture.view.mRenderer.fontWidth * 3.5f
                y = fixture.view.getPointY(4) + fixture.view.mRenderer.fontLineSpacing / 2f
            })
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(now, now, action, 1, pointer, point,
                    0, if (action == MotionEvent.ACTION_DOWN) MotionEvent.BUTTON_PRIMARY else 0,
                    1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0)
                try { assertTrue(fixture.view.onTouchEvent(event)) } finally { event.recycle() }
            }
        }
        assertEquals("\u001b[<0;4;5M\u001b[<0;4;5m", telnet.take())
        onMain {
            assertEquals(0, fixture.keyboardRequests)
        }
        awaitTapConfirmation()
        onMain { assertEquals(0, fixture.keyboardRequests) }
    }

    @Test
    fun horizontalSwipeDoesNotBecomeARemoteClick() {
        output("\u001b[?1000h\u001b[?1006h")
        val size = onMain { fixture.view.width.toFloat() to fixture.view.height.toFloat() }
        touches(
            step(0, MotionEvent.ACTION_DOWN, size.first * 0.2f to size.second * 0.5f),
            step(40, MotionEvent.ACTION_MOVE, size.first * 0.7f to size.second * 0.5f),
            step(80, MotionEvent.ACTION_UP, size.first * 0.7f to size.second * 0.5f),
            pumpRemoteFrames = true,
        )
        awaitTapConfirmation()
        assertClickCount(0)
    }

    @Test
    fun draggingTheSecondTouchOfADoubleTapDoesNotClickAtItsEndpoint() {
        output("\u001b[?1000h\u001b[?1006h")
        val point = onMain {
            fixture.view.mRenderer.fontWidth * 3.5f to (fixture.view.getPointY(4) + fixture.view.mRenderer.fontLineSpacing / 2f)
        }
        val moved = point.first + fixture.dp(150) to point.second
        val steps = tap() + listOf(
            step(110, MotionEvent.ACTION_DOWN, point),
            step(150, MotionEvent.ACTION_MOVE, moved),
            step(190, MotionEvent.ACTION_UP, moved),
        )
        touches(*steps.toTypedArray(), pumpRemoteFrames = true)
        awaitTapConfirmation()
        assertClickCount(1)
    }

    @Test
    fun sixLineTouchDragSendsSixRemoteWheelNotches() {
        output("\u001b[?1000h\u001b[?1006h")
        val steps = onMain {
            val view = fixture.view
            val lineHeight = view.mRenderer.fontLineSpacing.toFloat()
            val start = view.mRenderer.fontWidth * 3.5f to (view.getPointY(4) + lineHeight / 2f)
            val end = start.first to start.second + 6f * lineHeight
            assertTrue("The controlled drag must exceed touch slop",
                6f * lineHeight > ViewConfiguration.get(view.context).scaledTouchSlop)
            listOf(
                step(0, MotionEvent.ACTION_DOWN, start),
                step(40, MotionEvent.ACTION_MOVE, end),
                // CANCEL excludes fling distance from the measured six-line drag.
                step(80, MotionEvent.ACTION_CANCEL, end),
            )
        }

        touches(*steps.toTypedArray(), pumpRemoteFrames = true)

        assertEquals("Six line heights must send six wheel notches at the starting cell",
            "\u001b[<64;4;5M".repeat(6), telnet.take())
        onMain { assertEquals(0, fixture.keyboardRequests) }
    }

    @Test
    fun dragCanReverseAnActiveFlingWithoutReplayingOldWheelEvents() = assertDragAfterFling(reverse = true)

    @Test
    fun dragCanContinueInTheSameDirectionAfterStoppingAnActiveFling() = assertDragAfterFling(reverse = false)

    @Test
    fun tapThatStopsAnActiveFlingDoesNotClickButTheNextTapWorks() {
        output("\u001b[?1000;1006h")

        touchAfterFling(*tap().toTypedArray())
        awaitTapConfirmation()
        assertClickCount(0)

        touches(*tap().toTypedArray())
        awaitTapConfirmation()
        assertClickCount(1)
    }

    @Test
    fun localTapImmediatelyAfterBrakingStillRequestsTheKeyboard() {
        val rows = onMain { fixture.view.mEmulator.rows }
        output("\u001b[?2004h" + (0 until rows + 60).joinToString("") { "line-$it\r\n" })

        touchAfterFling(*(tap() + tap(startMs = 110)).toTypedArray())
        awaitTapConfirmation()
        assertEquals("Scrolling the local history must not send input", "", telnet.take())
        onMain { assertEquals("Only the tap after braking should request the keyboard", 1, fixture.keyboardRequests) }
    }

    @Test
    fun cancelledMouseScrollDoesNotConsumeTheNextTap() {
        output("\u001b[?1000h\u001b[?1006h")

        touches(*dragAndCancel().toTypedArray(), pumpRemoteFrames = true)
        assertTrue("The cancelled sequence must have actually scrolled", telnet.take().contains("\u001b[<64;"))
        touches(*tap().toTypedArray())
        awaitTapConfirmation()

        assertClickCount(1)
    }

    @Test
    fun longPressDoesNotBecomeAMouseClickOrKeyboardRequest() {
        output("\u001b[5;1Hselectable content\u001b[?1000h\u001b[?1006h")
        // The press lands on drawn content: zero-based row 4, column 3.
        drawnRow(4, "selectable content")
        val point = onMain {
            fixture.view.mRenderer.fontWidth * 3.5f to
                (fixture.view.getPointY(4) + fixture.view.mRenderer.fontLineSpacing / 2f)
        }
        touches(step(0, MotionEvent.ACTION_DOWN, point),
            step(ViewConfiguration.getLongPressTimeout().toLong() + 150, MotionEvent.ACTION_UP, point))
        awaitTapConfirmation()
        assertEquals("", telnet.take())
        onMain { assertEquals(0, fixture.keyboardRequests) }
    }

    @Test
    fun asymmetricPinchChangesFontWithoutSendingWheelOrLastFingerTap() {
        output("\u001b[?1000h\u001b[?1006h")
        val fontSizes = mutableListOf<Float>()
        val initialFontSize = onMain {
            fixture.controller.onFontSizeSp = { fontSizes += it }
            fixture.controller.fontSizeSp
        }
        val pointerDown = MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
        val pointerUp = MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
        fun point(x: Int, y: Int) = fixture.dp(x) to fixture.dp(y)
        val stationary = point(100, 100)

        touches(
            step(0, MotionEvent.ACTION_DOWN, stationary),
            step(30, pointerDown, stationary, point(240, 310)),
            step(70, MotionEvent.ACTION_MOVE, stationary, point(320, 430)),
            step(110, MotionEvent.ACTION_MOVE, stationary, point(410, 570)),
            step(150, MotionEvent.ACTION_MOVE, stationary, point(500, 710)),
            step(190, pointerUp, stationary, point(500, 710)),
            step(230, MotionEvent.ACTION_MOVE, point(100, 380)),
            step(260, MotionEvent.ACTION_UP, point(100, 380)),
            pumpRemoteFrames = true,
        )
        awaitTapConfirmation()

        assertEquals("A pinch must not also scroll the remote program", "", telnet.take())
        onMain {
            assertTrue("Pinching must continue across the first font resize", fontSizes.size >= 2)
            assertTrue(fixture.controller.fontSizeSp > initialFontSize)
            assertEquals(0, fixture.keyboardRequests)
        }
    }

    @Test
    fun readingHistoryKeepsVisibleContentWhenNormalSessionOutputArrives() {
        val rows = onMain { fixture.view.mEmulator.rows }
        output((0 until rows + 60).joinToString(separator = "", transform = { "line-${it.toString().padStart(3, '0')}\r\n" }))
        touches(*dragAndCancel().toTypedArray())
        val top = onMain { fixture.view.topRow }
        assertTrue("The gesture must leave the viewport in history", top < 0)
        val before = drawnRows()

        // Remote output through the kernel projection and TerminalController.onTextChanged, not a
        // direct screen update.
        output("\r\nnew-output-byte")

        assertEquals("One new history row must shift the reading anchor", top - 1, onMain { fixture.view.topRow })
        assertEquals("New output must not replace the content being read", before, drawnRows())
        assertEquals("Reading history must not generate remote input", "", telnet.take())
        onMain {
            assertEquals(0, fixture.keyboardRequests)
            fixture.view.setTopRow(0)
        }
        assertTrue("Back at the bottom the new row is drawn", drawnRows().contains("new-output-byte"))
    }

    @Test
    fun untrackedAlternateScreenRoutesArrowsWithOrWithoutAlternateScrollMode() {
        output("\u001b[?1049h\u001b[?1l\u001b[?2004h")
        onMain {
            assertTrue(fixture.view.mEmulator.isAlternateBufferActive)
            assertTrue((fixture.view.mEmulator as KernelScreen).isBracketedPasteMode)
        }

        for (request in listOf("\u001b[?1007l", "\u001b[?1007h")) {
            output(request)
            touches(*dragAndCancel().toTypedArray(), pumpRemoteFrames = true)
            val actual = telnet.take()
            val up = "\u001b[A"
            assertTrue("An untracked alternate screen must receive input", actual.isNotEmpty())
            assertEquals("The entire batch must consist only of Up keys", up.repeat(actual.length / up.length), actual)
            onMain { assertEquals(0, fixture.keyboardRequests) }
        }
    }

    @Test
    fun remoteOwnedMouseInputRevealsTheCurrentScreenInsteadOfActingBehindHistory() {
        val rows = onMain { fixture.view.mEmulator.rows }
        output((0 until rows + 30).joinToString("") { "history-$it\r\n" })
        onMain { fixture.view.setTopRow(-8) }
        output("\u001b[?1000;1006h")
        onMain { assertTrue(fixture.view.topRow < 0) }

        touches(*tap().toTypedArray())
        assertTrue(telnet.take().contains("\u001b[<0;"))
        onMain {
            assertEquals(0, fixture.view.topRow)
            assertEquals(1, fixture.keyboardRequests)
            fixture.view.setTopRow(-8)
        }
        touches(*dragAndCancel().toTypedArray(), pumpRemoteFrames = true)
        assertTrue(telnet.take().contains("\u001b[<64;"))
        onMain {
            assertEquals(0, fixture.view.topRow)
            assertEquals("Dragging after a tap must not request the keyboard again", 1, fixture.keyboardRequests)
        }
    }

    @Test
    fun bracketedPasteChangeDoesNotInterruptAnExistingWheelGesture() {
        output("\u001b[?1000;1006;2004h")
        val generation = onMain { fixture.view.mEmulator.inputModeGeneration }
        val (down, firstMove, lastMove, cancel) = dragAndCancel()
        // The gesture stays open while the program turns bracketed paste off.
        val downTime = touches(down, firstMove, pumpRemoteFrames = true)
        assertTrue("The first drag frames must scroll the program", telnet.take().contains("\u001b[<64;"))
        output("\u001b[?2004l")
        onMain {
            assertEquals(generation, fixture.view.mEmulator.inputModeGeneration)
            assertFalse((fixture.view.mEmulator as KernelScreen).isBracketedPasteMode)
        }
        touches(lastMove.copy(delayMs = 0), cancel.copy(delayMs = cancel.delayMs - lastMove.delayMs),
            pumpRemoteFrames = true, downTime = downTime)
        assertTrue("Later drag frames must still reach the same scroll owner", telnet.take().contains("\u001b[<64;"))
    }

    /** [count] new clicks since the last read, and [keyboard] keyboard requests in all. */
    private fun assertClickCount(count: Int, keyboard: Int = count) {
        // tap() targets zero-based column 3, row 4, hence SGR coordinates 4;5.
        val click = "\u001b[<0;4;5M\u001b[<0;4;5m"
        assertEquals(click.repeat(count), telnet.take())
        assertEquals("Each touch tap must request IME without duplicating its remote click", keyboard,
            onMain { fixture.keyboardRequests })
    }

    /** The rows drawn at the current viewport, once a frame for it is drawn, without trailing blank rows. */
    private fun drawnRows(): String {
        val canvas = onMain { Canvas(Bitmap.createBitmap(fixture.view.width, fixture.view.height, Bitmap.Config.ARGB_8888)) }
        var rows = ""
        telnet.await("frame drawn at the viewport") {
            onMain {
                val view = fixture.view
                val screen = view.mEmulator as KernelScreen
                view.draw(canvas)
                val frame = screen.drawn
                rows = screen.visibleText(view.topRow).trimEnd()
                frame != null && frame.firstRow() == view.topRow && rows.isNotEmpty()
            }
        }
        return rows
    }

    /** Draws the view until the frame at its viewport starts zero-based [row] with [text]. */
    private fun drawnRow(row: Int, text: String) {
        val canvas = onMain { Canvas(Bitmap.createBitmap(fixture.view.width, fixture.view.height, Bitmap.Config.ARGB_8888)) }
        telnet.await("row $row drawn with $text") {
            onMain {
                val view = fixture.view
                val screen = view.mEmulator as KernelScreen
                view.draw(canvas)
                screen.drawn?.firstRow() == view.topRow &&
                    screen.visibleText(view.topRow).lines().getOrNull(row)?.startsWith(text) == true
            }
        }
    }

    private fun tap(startMs: Long = 0): List<TouchStep> = onMain {
        val view = fixture.view
        val point = view.mRenderer.fontWidth * 3.5f to (view.getPointY(4) + view.mRenderer.fontLineSpacing / 2f)
        listOf(step(startMs, MotionEvent.ACTION_DOWN, point), step(startMs + 30, MotionEvent.ACTION_UP, point))
    }

    private fun dragAndCancel(): List<TouchStep> = onMain {
        val x = fixture.view.width / 2f
        val height = fixture.view.height.toFloat()
        listOf(
            step(0, MotionEvent.ACTION_DOWN, x to height * 0.25f),
            step(40, MotionEvent.ACTION_MOVE, x to height * 0.45f),
            step(80, MotionEvent.ACTION_MOVE, x to height * 0.70f),
            step(110, MotionEvent.ACTION_CANCEL, x to height * 0.70f),
        )
    }

    private data class TouchStep(val delayMs: Long, val action: Int, val points: List<Pair<Float, Float>>)

    private fun step(delayMs: Long, action: Int, vararg points: Pair<Float, Float>) = TouchStep(delayMs, action, points.toList())

    private fun assertDragAfterFling(reverse: Boolean) {
        output("\u001b[?1000;1006h")
        val (start, end) = onMain {
            val view = fixture.view
            val x = view.width * 0.5f
            val top = x to view.height * 0.25f
            val bottom = x to view.height * 0.75f
            if (reverse) bottom to top else top to bottom
        }
        touchAfterFling(
            step(0, MotionEvent.ACTION_DOWN, start),
            step(40, MotionEvent.ACTION_MOVE, end),
            step(80, MotionEvent.ACTION_CANCEL, end),
        )
        awaitTapConfirmation()
        val actual = telnet.take()
        val direction = if (reverse) 65 else 64
        val wheel = Regex("\u001b\\[<$direction;[0-9]+;[0-9]+M")
        assertTrue("The drag must scroll even when its press stopped a fling", actual.isNotEmpty())
        assertEquals("Dispatch only wheel events in the new drag direction", "", actual.replace(wheel, ""))
        onMain { assertEquals(0, fixture.keyboardRequests) }
    }

    private fun motion(): ScrollMotion = TerminalView::class.java.getDeclaredField("mMotion")
        .apply { isAccessible = true }.get(fixture.view) as ScrollMotion

    /**
     * A drag that ends in a fling, then [next] while the fling still runs. The view has no window, so the fling
     * waits for frames nobody pumps while the input of the first drag is read off the main thread.
     */
    private fun touchAfterFling(vararg next: TouchStep) {
        val tracking = onMain {
            val view = fixture.view
            fun point(fraction: Float) = view.width * 0.5f to view.height * fraction
            val first = listOf(
                step(0, MotionEvent.ACTION_DOWN, point(0.25f)),
                step(20, MotionEvent.ACTION_MOVE, point(0.40f)),
                step(40, MotionEvent.ACTION_MOVE, point(0.60f)),
                step(60, MotionEvent.ACTION_UP, point(0.75f)),
            )
            // The second part is timed back by its own length from a later clock reading, so this one starts that much
            // earlier too and its release stays at least 10 ms before the next press.
            val start = SystemClock.uptimeMillis() - 70L - next.last().delayMs
            // Only drag frames are pumped; the fling queued by the release waits for the next press to stop it.
            first.forEach { dispatchTouch(it, start, start + it.delayMs, pumpRemoteFrames = it.action == MotionEvent.ACTION_MOVE) }
            assertTrue("The first gesture must leave an active fling", motion().isRunning)
            if (!view.mEmulator.isMouseTrackingActive) {
                assertTrue("The first drag must have moved into local history", view.topRow < 0)
            }
            view.mEmulator.isMouseTrackingActive
        }
        val first = telnet.take()
        if (tracking) assertTrue("The first drag must have sent wheel events", first.contains("\u001b[<64;"))
        else assertEquals("", first)
        onMain {
            assertTrue("The fling must still run when the next press arrives", motion().isRunning)
            val nextStart = SystemClock.uptimeMillis() - next.last().delayMs
            var down = nextStart
            next.forEach {
                val eventTime = nextStart + it.delayMs
                if (it.action == MotionEvent.ACTION_DOWN) down = eventTime
                dispatchTouch(it, down, eventTime, pumpRemoteFrames = true)
                if (it.action == MotionEvent.ACTION_DOWN) {
                    assertFalse("The second press must stop the old fling", motion().isRunning)
                }
            }
        }
    }

    /**
     * Schedule real-time events on the main looper; never sleep or wait on that thread. [downTime] continues a
     * gesture whose press an earlier call sent. Returns the press time of the last gesture.
     */
    private fun touches(vararg steps: TouchStep, pumpRemoteFrames: Boolean = false, downTime: Long? = null): Long {
        val completed = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val pressed = AtomicLong()
        val token = Any()
        onMain {
            val start = SystemClock.uptimeMillis()
            pressed.set(downTime ?: start)
            steps.forEachIndexed { index, touch ->
                mainHandler.postAtTime({
                    if (failure.get() == null) {
                        try {
                            val now = SystemClock.uptimeMillis()
                            if (touch.action == MotionEvent.ACTION_DOWN) pressed.set(now)
                            dispatchTouch(touch, pressed.get(), now, pumpRemoteFrames)
                        } catch (error: Throwable) {
                            failure.set(error)
                            completed.countDown()
                        }
                    }
                    if (index == steps.lastIndex) completed.countDown()
                }, token, start + touch.delayMs)
            }
        }
        try {
            await(completed, "Touch sequence did not complete")
        } finally {
            onMain { mainHandler.removeCallbacksAndMessages(token) }
        }
        failure.get()?.let { throw it }
        return pressed.get()
    }

    private fun dispatchTouch(touch: TouchStep, downTime: Long, eventTime: Long, pumpRemoteFrames: Boolean) {
        val properties = Array(touch.points.size) { pointer ->
            MotionEvent.PointerProperties().apply {
                id = pointer
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coordinates = Array(touch.points.size) { pointer ->
            MotionEvent.PointerCoords().apply {
                x = touch.points[pointer].first
                y = touch.points[pointer].second
                pressure = 1f
                size = 1f
            }
        }
        val event = MotionEvent.obtain(
            downTime, eventTime, touch.action, touch.points.size, properties, coordinates,
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
        )
        try {
            assertTrue(fixture.view.onTouchEvent(event))
            if (pumpRemoteFrames) pumpPendingScrollFrame()
        } finally {
            event.recycle()
        }
    }

    private fun pumpPendingScrollFrame() {
        // postOnAnimation cannot run for an unattached view. Invoke only an actually queued frame,
        // without constructing private gesture objects or replacing the production scroll path.
        val posted = TerminalView::class.java.getDeclaredField("mScrollFramePosted").apply { isAccessible = true }
        if (!posted.getBoolean(fixture.view)) return
        val frame = TerminalView::class.java.getDeclaredField("mScrollFrame").apply { isAccessible = true }
            .get(fixture.view) as Runnable
        fixture.view.removeCallbacks(frame)
        frame.run()
    }

    /**
     * Remote output, applied by the terminal and shown to the view before this returns. The view is drawn as well: a
     * program hears of the mouse only where its grid is.
     */
    private fun output(text: String) {
        telnet.output(text)
        instrumentation.waitForIdleSync()
        val canvas = onMain { Canvas(Bitmap.createBitmap(fixture.view.width, fixture.view.height, Bitmap.Config.ARGB_8888)) }
        telnet.await("the grid drawn") { onMain { fixture.view.draw(canvas); fixture.view.mEmulator.isGridDrawn } }
    }

    private fun awaitTapConfirmation() {
        val confirmed = CountDownLatch(1)
        val barrier = Runnable { confirmed.countDown() }
        mainHandler.postDelayed(barrier, ViewConfiguration.getDoubleTapTimeout().toLong() + 100)
        try {
            await(confirmed, "Main looper did not pass the double-tap timeout")
        } finally {
            mainHandler.removeCallbacks(barrier)
        }
    }

    private fun await(latch: CountDownLatch, message: String) {
        assertTrue(message, latch.await(10, TimeUnit.SECONDS))
    }

    private fun <T> onMain(block: () -> T): T {
        val task = FutureTask(Callable { block() })
        instrumentation.runOnMainSync(task)
        return try {
            task.get(10, TimeUnit.SECONDS)
        } catch (error: ExecutionException) {
            throw (error.cause ?: error)
        }
    }

    private class Fixture(context: Context, ts: TermSession) {
        private val density = context.resources.displayMetrics.density
        val controller = ts.controller
        val session = ts.session
        val view = TerminalView(context, null)
        var keyboardRequests = 0

        init {
            controller.view = view
            controller.cursorBlink = false
            controller.fontSizeSp = 16f
            controller.onKeyboardRequest = { keyboardRequests++; false }
            view.setTerminalViewClient(controller)
            view.setTextSize(dp(16).toInt())
            view.layout(0, 0, dp(600).toInt(), dp(800).toInt())
            view.attachSession(session)
            assertNotNull("Nonzero layout and attached session must initialize the emulator", view.mEmulator)
            assertFalse("This fixture intentionally has no attached window", view.isAttachedToWindow)
        }

        fun dp(value: Int): Float = value * density
    }
}
