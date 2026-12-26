package com.briqt.moke.terminal

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.*
import com.briqt.moke.data.Host
import com.briqt.moke.data.HostProtocol
import com.briqt.moke.data.StoreResult
import com.briqt.moke.data.summary
import com.briqt.moke.ui.PreviewTestStorage
import com.briqt.moke.ui.finishTerminalApplication
import com.termux.view.ScrollMotion
import com.termux.view.ScrollViewport
import com.termux.view.TerminalEngine
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import com.termux.view.textselection.TextSelectionCursorController
import com.termux.view.textselection.TextSelectionHandleView
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.time.Duration
import java.util.function.IntConsumer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowToast

/**
 * A gesture over the history of a terminal, drawn as a view does it: move, then draw what the screen has. The far end
 * is a socket of the test, so that it decides what comes when.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class])
class KernelScrollTest {
    private val app = ApplicationProvider.getApplicationContext<MokeApplication>()

    @After fun finishApplication() = finishTerminalApplication(timeoutMs = 20_000L)

    private class Hand(val session: TermSession, private val far: Socket, private val lines: Int) {
        private val peer = far.getOutputStream()
        val screen = session.session.emulator as KernelScreen
        /** Where the history began with all of the numbered lines there. */
        var origin = 0L
        private val view = ScrollViewport()

        private fun observe() = screen.screen.run { view.observe(historyShift, historyGeneration, activeTranscriptRows) }
        val top get() = view.topRow()
        private val fraction get() = view.fraction().toFloat()

        /** The finger goes down, or moves by [rows]. */
        fun touch() { observe(); screen.scroll(1, top, fraction) }
        fun drag(rows: Double) {
            observe()
            view.movePixels(rows, 1.0)
            screen.scroll(1, top, fraction)
        }
        fun jump(row: Double) {
            observe()
            view.setPosition(row)
            screen.viewport(1, top, fraction)
        }

        /** Draws a refresh. The frame drawn, or null while there is none. */
        fun draw(): VtFrame? {
            observe()
            return (screen.frame(1, top, fraction) as VtFrame?)?.also { screen.displayed(it) }
        }
        /** Whether what is drawn is exactly where the hand is. */
        fun exact(frame: VtFrame?) = frame != null && screen.drawnRow == top && frame.fraction() == fraction
        fun first() = checkNotNull(screen.drawn).run { line(firstRow()).text() }
        /** The number of the line that belongs there. */
        fun number() = lines - ROWS + 1 + top + (screen.screen.historyShift - origin)
        fun right() = first() == "line ${number()}"
        fun feed(text: String) { peer.write(text.toByteArray()); peer.flush() }
        /** The far end is gone. The screen stays, and nothing changes it any more but the test. */
        fun end() = peer.close()

        private var mark = 0
        /** Ends [text] with a title of its own, which the screen has once it has all that came before. */
        fun mark(text: String): String {
            peer.write("$text\u001b]2;mark ${++mark}\u0007".toByteArray())
            peer.flush()
            return "mark $mark"
        }
        private val input = StringBuilder()
        private var written = 0
        private var keys = 0
        /** All that came then, the mouse and anything else. */
        var raw = ""
            private set
        suspend fun arrows(until: suspend (String, () -> Boolean) -> Unit): Int { mouse(until); return keys }
        /** All that has come so far, without waiting for more. */
        fun sent(): String {
            while (far.getInputStream().available() > 0) input.append(far.getInputStream().read().toChar())
            return input.toString()
        }
        /** What the mouse sent since the last call, once a word that is written after it has come through as well. */
        suspend fun mouse(until: suspend (String, () -> Boolean) -> Unit): List<String> {
            val word = "word ${++written}."
            session.transport.write(word)
            until(word) {
                while (far.getInputStream().available() > 0) input.append(far.getInputStream().read().toChar())
                input.contains(word)
            }
            keys = Regex("\u001b\\[[AB]|\u001bO[AB]").findAll(input).count()
            raw = input.replaceFirst(Regex.fromLiteral(word), "")
            return Regex("\u001b\\[<(\\d+;\\d+;\\d+[Mm])").findAll(input).map { it.groupValues[1] }.toList()
                .also { input.clear() }
        }
        /** Whether nothing was asked for that is not here. */
        fun settled() = !(FETCHING.get(screen) as Boolean)
    }

    /** Until [text] has come through and everything asked for since is here. */
    private suspend fun Hand.all(text: String = "") {
        val title = mark(text)
        until(title) { draw(); screen.title == title && settled() }
        draw()
    }

    private suspend fun until(label: String, condition: () -> Boolean) {
        val limit = System.nanoTime() + 20_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < limit) { label }
            settle()
        }
    }
    /** The same with a clock that goes slower than the real one, a refresh at a time, or hardly goes at all. */
    private suspend fun soon(label: String, step: Long = 20, condition: () -> Boolean) {
        val start = System.nanoTime()
        var refreshes = if (step < 20) 1L else 0L
        while (!condition()) {
            val waited = System.nanoTime() - start
            check(waited < 20_000_000_000L) { label }
            val next = waited / 100_000_000L >= refreshes
            if (next) refreshes++
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(if (next) step else 0))
            yield()
        }
    }
    private suspend fun settle() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(4))
        yield()
    }
    /** [lines] numbered lines, the last one on the last row of a screen of 40 by [ROWS]. */
    private fun terminal(lines: Int, test: suspend Hand.() -> Unit) = runBlocking {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val host = Host(hostProtocol = HostProtocol.TELNET, host = "127.0.0.1", port = server.localPort)
            assertTrue(app.kernelStores.putHost(host, false) is StoreResult.Saved)
            val session = app.sessions.open(host.summary(), networkEpoch = 0, ephemeral = true)
            try {
                session.session.updateSize(40, ROWS, 8, 16)
                server.soTimeout = 20_000
                withContext(Dispatchers.IO) { server.accept() }.use { peer ->
                    val hand = Hand(session, peer, lines)
                    hand.screen.viewport(1, 0, 0f)
                    // Without what was written while it connected.
                    hand.all("\u001b[H\u001b[2J\u001b[3J" + (1..lines).joinToString("\r\n") { "line $it" })
                    assertTrue(hand.screen.visibleText(0).endsWith("line $lines"))
                    assertEquals(lines - ROWS, hand.screen.screen.activeTranscriptRows)
                    hand.origin = hand.screen.screen.historyShift
                    hand.test()
                }
            } finally {
                app.sessions.close(session.id)
                // Stores outlive a test, and a page that lists many hosts shows only the first of them.
                app.kernelStores.removeHost(host.id)
            }
        }
    }

    /** Half a screen is held beyond what is drawn on either side, or all there is. */
    private fun Hand.roomy(): Boolean {
        val frame = draw() ?: return false
        val (held, history) = frame.stamp to frame.historyDepth()
        val first = frame.firstRow() - ROWS / 2
        val end = frame.firstRow() + frame.rowCount() + ROWS / 2
        return exact(frame) && held.firstRow <= maxOf(first, -history) &&
            held.firstRow + held.rowCount >= minOf(end, ROWS)
    }

    @Test(timeout = 60_000) fun everyMoveIsDrawnAtOnceAndMostNeedNoFrame() = terminal(400) {
        touch()
        until("rows above the screen") { roomy() }
        assertEquals(2 * ROWS, checkNotNull(screen.drawn).stamp.rowCount)
        val frames = mutableSetOf<Long>()
        // Slowly up and down again, a refresh after each move.
        for (step in 1..600) {
            drag(if (step <= 400) -0.37 else 0.37)
            val frame = checkNotNull(draw())
            assertTrue("step $step", exact(frame))
            assertTrue("step $step", right())
            // What is read out or copied has no row that is not on the screen.
            val lines = screen.visibleText(top).lines()
            assertEquals(ROWS + (if (frame.fraction() > 0f) 1 else 0), lines.size)
            assertEquals("line ${400 - ROWS + top + lines.size}", lines.last())
            frames += frame.stamp.frameId
            until("the next rows") { roomy() }
        }
        assertTrue("${frames.size} frames for 222 rows", frames.size in 10..60)

        var pressed: VtPress? = null
        val word = checkNotNull(screen.drawn).firstRow() + 2
        assertTrue(screen.press(word, 6, true, SelectionCaps(false, false, false), SelectionEvidence()) { pressed = it })
        until("a word is held") { draw(); pressed != null && screen.held?.let(screen::drawnRecord) != null }
        var copied: VtCopy? = null
        assertTrue(screen.copyRange(checkNotNull(screen.held)) { text, _ -> copied = text })
        until("the word is copied") { copied != null }
        assertEquals("${400 - ROWS + 3 + top}", (copied as VtCopy.Text).text)
    }

    /**
     * Output comes in [batches], and what is drawn stays the same rows. Those that went out of a full history may
     * stay until the next ones are here, however long that takes, but never go back.
     */
    private suspend fun Hand.read(batches: Int, move: (Int) -> Double?) {
        var last = number()
        assertTrue(right())
        for (batch in 1..batches) {
            val moved = move(batch)
            if (moved != null) {
                // A finger that rests between two moves has the rows around the screen.
                touch()
                until("rows around the screen") { roomy() }
            }
            val title = mark("more $batch\r\n".repeat(batch % 4 + 1))
            if (moved != null) {
                drag(moved)
                last = minOf(last, number())
            }
            fun look(): Boolean {
                val frame = checkNotNull(draw())
                val there = exact(frame)
                val shown = first().removePrefix("line ").toLong()
                if (top > ROWS - 2000) {
                    if (moved != null) assertTrue("batch $batch", there)
                    assertEquals("batch $batch", number(), shown)
                } else assertTrue("batch $batch: $shown", shown in last..number())
                last = shown
                return there && right()
            }
            repeat(6) { look(); settle() }
            until("the rows of batch $batch") { look() && screen.title == title }
        }
        all()
        assertTrue(exact(draw()) && right())
    }

    @Test(timeout = 60_000) fun outputMovesNoRowThatIsRead() = terminal(1000) {
        drag(-600.4)
        until("the history") { roomy() }
        read(40) { if (it % 2 == 0) 0.2 else -0.2 }
        // Long after the last touch, frames hold no more than what is drawn.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        read(40) { null }
        val frame = checkNotNull(screen.drawn)
        assertEquals(frame.rowCount(), frame.stamp.rowCount)
        assertEquals(frame.rowCount(), screen.visibleText(top).lines().size)
    }

    @Test(timeout = 60_000) fun theOldestRowsOfAFullHistoryLeaveOneByOne() = terminal(1990) {
        drag(-1960.0)
        until("the history") { roomy() }
        read(30) { if (it < 15) -0.1 else null }
        assertEquals(2000 - ROWS, screen.screen.activeTranscriptRows)
        assertEquals("the oldest row is drawn first", ROWS - 2000, top)
        assertEquals(ROWS, screen.visibleText(top).lines().size)
    }

    @Test(timeout = 60_000) fun aGestureAheadOfTheRowsStopsAtTheLastOneAndAJumpDoesNot() = terminal(400) {
        touch()
        until("rows above the screen") { roomy() }
        drag(-100.5)
        val edge = checkNotNull(draw())
        assertEquals(edge.stamp.firstRow, edge.firstRow())
        assertEquals(ROWS, screen.visibleText(-ROWS).lines().size)
        until("the rows it went to") { exact(draw()) }
        assertTrue(right() && top == -101)
        // From far away nothing is drawn on the way.
        val old = first()
        jump(-300.0)
        until("the rows jumped to") {
            val there = exact(draw())
            assertTrue(if (there) right() else first() == old)
            there
        }
        jump(0.0)
        until("the last rows") { exact(draw()) }
        assertTrue(right())
    }

    @Test(timeout = 60_000) fun onlyAGestureOverHistoryAsksForMoreRows() = terminal(400) {
        fun held() = checkNotNull(screen.drawn).stamp.run { frameId to rowCount }
        // Following output, and at rest in the history.
        assertEquals(ROWS, held().second)
        all("\r\nnext")
        assertTrue(right() && held().second == ROWS)
        jump(-50.5)
        until("history") { exact(draw()) && settled() }
        assertEquals(ROWS + 1, held().second)
        val still = held()
        repeat(20) { draw(); assertTrue(settled()) }
        assertEquals(still, held())
    }

    @Test(timeout = 60_000) fun aTouchAsksOnceAndAMoveForAWhile() = terminal(400) {
        gated { gate, now ->
            var version = now.update.textVersion
            // What the next frame asks for after something came from the far end.
            suspend fun next(): UInt {
                val before = gate.asked.size
                screen.project(gate, now.copy(update = now.update.copy(textVersion = ++version)))
                soon("the next request") { gate.asked.size > before }
                soon("its frame") { settled() }
                return gate.asked.last().extraRows
            }
            touch()
            soon("the rows above") { gate.asked.size == 1 && settled() }
            assertEquals(ROWS, gate.asked.single().extraRows.toInt())
            assertEquals(0u, next())
            drag(-3.0)
            soon("the rows around") { settled() }
            assertEquals(ROWS + 3, gate.asked.last().extraRows.toInt())
            assertEquals(ROWS + 3, next().toInt())
            assertEquals("rows are named by the count they were seen with", now.update.shift, gate.asked.last().shift)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            assertEquals(0u, next())
            // Back at the last row there is only output to follow, until the finger goes on.
            drag(-1.0)
            assertEquals(ROWS + 4, next().toInt())
            drag(4.0)
            assertEquals(0, top)
            assertEquals(0u, next())
            touch()
            soon("the rows above again") { settled() }
            drag(-0.5)
            assertTrue(exact(draw()) && right())
            // Another view starts without the gesture of the one before.
            drag(-1.0)
            screen.detachView(1)
            screen.viewport(2, 0, 0f)
            var frame: VtFrame? = null
            soon("a frame for it") { frame = screen.frame(2, 0, 0f) as VtFrame?; frame != null }
            assertEquals(ROWS, checkNotNull(frame).stamp.rowCount)
        }
    }

    @Test(timeout = 60_000) fun anotherSizeOrScreenLeavesNothingAround() = terminal(400) {
        touch()
        until("rows above the screen") { roomy() && settled() }
        session.session.updateSize(30, ROWS - 2, 8, 16)
        assertNull(draw())
        until("the new size") { draw()?.terminalRows() == ROWS - 2 }
        assertEquals(ROWS - 2, screen.visibleText(top).lines().size)
        // The other screen has no history: a touch asks for nothing.
        session.session.updateSize(40, ROWS, 8, 16)
        all("\u001b[?1049h\u001b[Hfull")
        val full = checkNotNull(screen.drawn)
        assertTrue(full.alternate() && first() == "full" && full.stamp.rowCount == ROWS)
        touch()
        assertTrue(settled())
    }

    /** The terminal's own handle, with a stop before each part and each confirmation. */
    private class Gate(val real: TerminalHandle) : TerminalHandle(NoHandle) {
        var part = CompletableDeferred(Unit)
        var confirm = CompletableDeferred(Unit)
        val asked = mutableListOf<VtFrameRequest>()
        var refuse: (VtFrameRequest) -> Boolean = { false }
        /** So many confirmations come too late. */
        var late = 0
        /** The thread that draws made a call for a frame itself. */
        @Volatile var onMain = false
        private fun note() { if (Looper.getMainLooper().isCurrentThread) onMain = true }
        override suspend fun framePart(q: VtFrameRequest): ByteArray {
            val stop = part
            note()
            withContext(Dispatchers.Main) { asked += q }
            stop.await()
            if (refuse(q)) throw VtException.Limit()
            return real.framePart(q)
        }
        override suspend fun confirm(stamp: VtFrameStamp) {
            note()
            confirm.await()
            if (late > 0) {
                late--
                throw VtException.Stale()
            }
            real.confirm(stamp)
        }
    }

    /** What the screen hears of at once. Where it reads goes the other way, and comes back only with the next change. */
    private fun VtEngineUpdate.heard() = copy(events = emptyList(), reading = null)
    /** The state that the screen has as well. One that is still on its way would put the terminal's own handle back. */
    private suspend fun Hand.last(handle: TerminalHandle): TerminalProjection {
        val limit = System.nanoTime() + 20_000_000_000L
        while (true) {
            // Another one may come after this, and then the screen never has this one.
            val now = handle.next(0uL)
            val wait = minOf(limit, System.nanoTime() + 500_000_000L)
            while (System.nanoTime() < wait) {
                if ((STATE.get(screen) as VtEngineUpdate).heard() == now.update.heard()) return now
                settle()
            }
            check(System.nanoTime() < limit) { "the last state" }
        }
    }

    /** Puts a gate before the terminal. It stays as long as nothing comes from the far end. */
    private suspend fun Hand.gated(test: suspend (Gate, TerminalProjection) -> Unit) {
        val handle = checkNotNull(app.kernelHost.start().terminal(checkNotNull(session.transport.root)))
        try {
            val gate = Gate(handle)
            val now = last(handle)
            screen.project(gate, now)
            until("the frame of the gate") { draw(); settled() }
            gate.asked.clear()
            test(gate, now)
        } finally {
            handle.close()
        }
    }

    @Test(timeout = 60_000) fun aFrameThatComesAfterTheWayBackChangesNothing() = terminal(400) {
        gated { gate, _ ->
            touch()
            until("rows above the screen") { roomy() && settled() }
            for (stop in listOf("part", "confirm")) {
                val wait = CompletableDeferred<Unit>()
                if (stop == "part") gate.part = wait else gate.confirm = wait
                // Rows are asked for that end above the last one, and then nobody wants them.
                gate.asked.clear()
                drag(-ROWS - 1.0)
                draw()
                until("the request") { gate.asked.size == 1 }
                jump(0.0)
                // They come, and the ones that are asked for in their place do not yet.
                val next = CompletableDeferred<Unit>()
                gate.part = next
                wait.complete(Unit)
                until("another request") { gate.asked.size == 2 }
                assertTrue(stop, exact(draw()) && right())
                next.complete(Unit)
                until("all frames") { assertTrue(stop, exact(draw()) && right()); settled() }
                assertEquals(0, gate.asked.last().run { firstRow + extraRows.toInt() })
                assertEquals(2, gate.asked.size)
                touch()
                until("rows above the screen") { roomy() && settled() }
            }
        }
    }

    @Test(timeout = 60_000) fun aLateFrameDoesNotPullTheWayBackAwayAgain() = terminal(400) {
        gated { gate, _ ->
            touch()
            until("rows above the screen") { roomy() && settled() }
            drag(-13.0)
            until("rows around the screen") { roomy() && settled() }
            assertEquals(-25 to 36, checkNotNull(screen.drawn).stamp.run { firstRow to rowCount })
            // On the way up more rows are asked for, and the finger turns round before they are here.
            gate.asked.clear()
            val wait = CompletableDeferred<Unit>()
            gate.confirm = wait
            drag(-8.0)
            draw()
            until("the request") { gate.asked.size == 1 }
            assertEquals(-33, gate.asked.single().firstRow)
            drag(21.0)
            draw()
            assertEquals("the last row held", -1, screen.drawnRow)
            // Neither they nor the rows before reach the last one. Those that are closer stay.
            val next = CompletableDeferred<Unit>()
            gate.part = next
            wait.complete(Unit)
            until("another request") { gate.asked.size == 2 }
            draw()
            assertEquals(-1, screen.drawnRow)
            next.complete(Unit)
            until("the last row") { draw(); assertTrue(screen.drawnRow >= -1); exact(screen.drawn) && settled() }
            assertTrue(right())
        }
    }

    @Test(timeout = 60_000) fun anotherScreenLeavesTheOldRowsWhereTheyWere() = terminal(400) {
        gated { gate, now ->
            drag(-5.0)
            until("rows around the screen") { roomy() && settled() }
            val drawn = checkNotNull(screen.drawn)
            val text = first()
            val update = now.update
            val other = update.copy(alternate = true, screenEpoch = update.screenEpoch + 1, history = 0, shift = 0)
            for (next in listOf(other, update.cleared())) {
                gate.part = CompletableDeferred()
                screen.project(gate, now.copy(update = next))
                assertSame(drawn, draw())
                assertEquals(-5, drawn.firstRow())
                assertEquals(text, drawn.line(-5).text())
                // Nor does a press name one of its rows.
                assertNull(screen.drawn)
                assertFalse(screen.isGridDrawn())
                // It is no row of the new screen, whatever that one starts with.
                assertEquals(TerminalEngine.NOT_DRAWN, screen.drawnRow)
                assertEquals("", screen.visibleText(0))
                gate.part.cancel()
            }
        }
    }

    /** The state after the history was cleared. */
    private fun VtEngineUpdate.cleared() = copy(textVersion = textVersion + 1, cleared = textVersion + 1,
        historyGeneration = historyGeneration + 1, history = 0, shift = 0)

    @Test(timeout = 60_000) fun aPressKnowsOnlyTheRowsOnTheScreen() = terminal(400) {
        // The address goes on in the row after the last one that is drawn.
        val address = "https://example.org/" + "a".repeat(40)
        all("\r\n$address")
        drag(-1.0)
        until("rows around the screen") { roomy() && settled() }
        val frame = checkNotNull(screen.drawn)
        assertTrue(frame.stamp.firstRow + frame.stamp.rowCount > frame.firstRow() + frame.rowCount())
        suspend fun pressed(): String {
            var found: VtPress? = null
            val row = checkNotNull(screen.drawn).run { firstRow() + rowCount() - 1 }
            assertTrue(screen.press(row, 5, true, SelectionCaps(true, false, false), SelectionEvidence()) { found = it })
            until("a hit") { draw(); found != null }
            return checkNotNull((found as VtPress.Selected).hit).copyText
        }
        assertEquals(address.take(40), pressed())
    }

    /** The terminal in a window, with its last line drawn. */
    private inner class Shown(private val hand: Hand, val view: TerminalView) {
        private val canvas = Canvas(Bitmap.createBitmap(600, 400, Bitmap.Config.ARGB_8888))
        private val screen = hand.screen
        private var began = 0L
        /** Whether the window is drawn when it wants to be. */
        var seen = true
            set(value) {
                field = value
                view.invalidate()
            }

        fun draw() = view.draw(canvas)
        fun exact(): Boolean {
            draw()
            return screen.drawnRow == view.topRow && checkNotNull(screen.drawn).fraction() == view.viewportFraction()
        }
        fun touch(action: Int, y: Float) {
            if (action == MotionEvent.ACTION_DOWN) began = SystemClock.uptimeMillis()
            val event = MotionEvent.obtain(began, SystemClock.uptimeMillis(), action, 300f, y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { view.onTouchEvent(event) } finally { event.recycle() }
        }
        fun press() {
            val event = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, view.mRenderer.fontWidth * 2,
                view.getPointY(view.topRow + 3) + view.mRenderer.fontLineSpacing / 2f, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { assertTrue(hand.session.controller.onLongPress(event)) } finally { event.recycle() }
        }
        /** Output that comes between two refreshes. */
        suspend fun unseen(lines: Int, word: String) {
            seen = false
            val title = hand.mark((1..lines).joinToString("") { "\r\n$word $it" })
            soon("the output") { screen.title == title }
        }
        val start by lazy { handle("mStartHandle") }
        val end by lazy { handle("mEndHandle") }
        private fun handle(name: String): TextSelectionHandleView {
            val cursors = TerminalView::class.java.getDeclaredMethod("getTextSelectionCursorController")
                .apply { isAccessible = true }.invoke(view)
            return TextSelectionCursorController::class.java.getDeclaredField(name)
                .apply { isAccessible = true }.get(cursors) as TextSelectionHandleView
        }
    }

    private suspend fun Hand.window(test: suspend Shown.() -> Unit) {
        val window = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = window.get()
        val controller = session.controller
        val shown = Shown(this, TerminalView(activity, null))
        val previousPaused = ShadowChoreographer.isPaused()
        val previousDelay = ShadowChoreographer.getFrameDelay()
        try {
            // Refreshes come with the clock, or an animation would run to its end within one call.
            ShadowChoreographer.setPaused(true)
            ShadowChoreographer.setFrameDelay(Duration.ofMillis(15))
            controller.view = shown.view
            shown.view.apply {
                setTerminalViewClient(controller)
                setTextSize(16)
                isFocusableInTouchMode = true
                activity.setContentView(this, FrameLayout.LayoutParams(600, 400))
                window.windowFocusChanged(true)
                layout(0, 0, 600, 400)
                attachSession(session.session)
                viewTreeObserver.addOnPreDrawListener { shown.seen }
            }
            until("the last line") { shown.draw(); screen.visibleText(0).contains("line 400") && settled() }
            ShadowToast.reset()
            shown.test()
        } finally {
            ShadowChoreographer.setPaused(previousPaused)
            ShadowChoreographer.setFrameDelay(previousDelay)
            controller.view = null
            window.pause().stop().destroy()
        }
    }

    /** Output goes on while a finger rests: what it pressed stays under it as long as the history has it. */
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test(timeout = 60_000) fun aLongPressKeepsItsRowsOrSaysThatTheyAreGone() = terminal(400) { window {
        press()
        until("a selection") { draw(); view.isSelectingText }
        assertEquals(0, ShadowToast.shownToastCount())
        view.dismissTextSelectionMode()
        view.mokeScrollToBottom()
        until("no selection") { draw(); screen.drawn?.selectionId() == 0L && settled() }

        // The rows under the finger stay there, however many come before the selection is drawn.
        press()
        val pressed = checkNotNull(screen.drawn).run { line(3).text() }
        unseen(100, "next")
        seen = true
        until("a selection of what was pressed") { draw(); view.isSelectingText && settled() }
        until("its rows") { exact() }
        checkNotNull(screen.drawn).run {
            assertEquals(pressed, line(selectionStartRow()).text())
            assertEquals(firstRow() + 3, selectionStartRow())
        }
        view.dismissTextSelectionMode()
        view.mokeScrollToBottom()
        until("the last line again") { draw(); screen.visibleText(0).contains("next 100") && settled() }

        // A tap ends it at once. Nothing was too fast then, and what is read stays where it is.
        press()
        soon("a selection to end") { draw(); view.isSelectingText }
        unseen(5, "few")
        seen = true
        soon("its rows with more below") { exact() && view.topRow == -5 }
        assertTrue(view.isSelectingText)
        touch(MotionEvent.ACTION_DOWN, 300f)
        touch(MotionEvent.ACTION_UP, 300f)
        soon("the end of it") { draw(); !view.isSelectingText }
        repeat(5) { settle(); draw() }
        assertEquals(0, ShadowToast.shownToastCount())
        assertEquals(-5, view.topRow)
        view.mokeScrollToBottom()
        until("the last of the few") { draw(); screen.visibleText(0).contains("few 5") && settled() }

        // More rows than there is history for, before the finger is there.
        unseen(3000, "more")
        press()
        seen = true
        until("a word about it") { ShadowToast.shownToastCount() > 0 }
        assertEquals(app.getString(R.string.terminal_selection_missed), ShadowToast.getTextOfLatestToast())
        assertFalse(view.isSelectingText)

        // The same when it is gone as soon as it was shown, and the output is followed as before.
        until("the last line of those") { draw(); screen.visibleText(0).contains("more 3000") && settled() }
        ShadowToast.reset()
        press()
        soon("another selection") { draw(); view.isSelectingText }
        unseen(3000, "late")
        seen = true
        soon("a word about that") { draw(); ShadowToast.shownToastCount() > 0 }
        until("the output again") { draw(); screen.visibleText(0).contains("late 3000") && screen.drawnRow == 0 }
        assertFalse(view.isSelectingText)
    } }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test(timeout = 60_000) fun anotherHeightEndsASelectionAndTheTouchOnIt() = terminal(400) { window {
        press()
        until("a selection") { draw(); view.isSelectingText }
        touch(MotionEvent.ACTION_DOWN, 100f)
        touch(MotionEvent.ACTION_MOVE, 200f)
        assertTrue("${view.topRow}", view.topRow < -2)
        view.layout(0, 0, 600, 250)
        assertFalse(view.isSelectingText)
        until("the frame") { exact() && settled() }
        val first = first()
        touch(MotionEvent.ACTION_MOVE, 300f)
        touch(MotionEvent.ACTION_UP, 300f)
        until("the same rows") { exact() && settled() }
        assertEquals(first, first())
    } }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test(timeout = 60_000) fun aHandlePastTheEdgeSelectsWhatItWasLetGoOnAndNothingAfter() = terminal(400) { window {
        fun drawn() = checkNotNull(screen.drawn)
        /** The last row selected, by its text, and the last one drawn. */
        fun selected() = drawn().run { line(selectionEndRow()).text() }
        fun last() = drawn().run { line(firstRow() + rowCount() - 1).text() }
        fun rest(message: String) {
            val at = view.contentPosition()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
            assertEquals(message, at, view.contentPosition(), 0.0)
        }
        view.setTopRow(-200)
        until("rows with more below") { exact() }
        press()
        until("handles") { draw(); view.isSelectingText && end.isShowing }
        suspend fun beyond(rows: Int) {
            val from = view.contentPosition()
            until("rows under a finger that rests") { draw(); view.contentPosition() > from + rows }
        }
        /** Scrolls on by a step that is not drawn, and lets go there. */
        suspend fun letGoUnseen() {
            seen = false
            val from = view.contentPosition()
            until("one step more") { view.contentPosition() > from }
            end.touch(MotionEvent.ACTION_UP, 400f)
        }

        // Output between the last step and its frame moves the rows, and the handle has the same ones.
        end.touch(MotionEvent.ACTION_DOWN)
        end.touch(MotionEvent.ACTION_MOVE, 400f)
        beyond(3)
        letGoUnseen()
        val row = view.topRow
        unseen(5, "next")
        soon("other row numbers") { view.topRow == row - 5 }
        seen = true
        until("the last row where it was let go") { exact() && selected() == last() }

        // Scrolled away before that frame came, what is there later is not what it was let go on.
        end.touch(MotionEvent.ACTION_DOWN)
        end.touch(MotionEvent.ACTION_MOVE, 400f)
        beyond(3)
        until("the last row selected") { exact() && selected() == last() }
        letGoUnseen()
        val target = view.contentPosition()
        val before = selected()
        touch(MotionEvent.ACTION_DOWN, 100f)
        touch(MotionEvent.ACTION_MOVE, 160f)
        assertTrue(view.contentPosition() < target)
        seen = true
        until("rows elsewhere") { exact() }
        touch(MotionEvent.ACTION_MOVE, 160f - ((target - view.contentPosition()) * view.mRenderer.fontLineSpacing).toFloat())
        assertEquals(target, view.contentPosition(), 0.001)
        until("the rows it was let go on") { exact() && settled() }
        repeat(5) { settle(); draw() }
        assertEquals(before, selected())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
        touch(MotionEvent.ACTION_CANCEL, 160f)

        // Another finger ends a drag, wherever it comes down, and what the first does then is nothing.
        fun move() = end.touch(MotionEvent.ACTION_MOVE, 420f)
        for ((name, another) in listOf<Pair<String, () -> Unit>>(
            "the same handle" to {
                end.touch(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 400f, 2)
                rest("two fingers")
                end.touch(MotionEvent.ACTION_POINTER_UP, 400f, 2)
            },
            "the other handle" to { start.touch(MotionEvent.ACTION_DOWN) },
            "the rows" to { touch(MotionEvent.ACTION_DOWN, 200f) },
        )) {
            end.touch(MotionEvent.ACTION_DOWN)
            end.touch(MotionEvent.ACTION_MOVE, 400f)
            beyond(1)
            another()
            assertFalse(name, end.isDragging)
            rest(name)
            move()
            rest("$name, and a move")
            end.touch(MotionEvent.ACTION_UP, 420f)
            start.touch(MotionEvent.ACTION_CANCEL)
            touch(MotionEvent.ACTION_CANCEL, 200f)
        }
    } }

    @Test(timeout = 60_000) fun aFrameTooLargeWithTheRowsAroundIsMadeWithoutThem() = terminal(400) {
        gated { gate, _ ->
            gate.refuse = { it.extraRows > 1u }
            for (step in 1..20) {
                drag(-0.7)
                until("step $step") { exact(draw()) }
                assertTrue(right())
            }
            assertEquals("asked once, then not again", 1, gate.asked.count(gate.refuse))
            assertNull(ShadowToast.getTextOfLatestToast())
        }
    }

    @Test(timeout = 60_000) fun aFirstFrameConfirmedTooLateIsAskedForAgain() = terminal(400) {
        end()
        until("the end") { !session.session.isRunning }
        gated { gate, _ ->
            screen.detachView(1)
            gate.late = 2
            screen.viewport(2, 0, 0f)
            soon("a frame") { screen.frame(2, 0, 0f) != null && settled() }
            assertEquals(3, gate.asked.size)
            assertTrue(gate.asked.all { it.binding == 2L && it.baseId == 0L })
        }
    }

    /** An update often comes in pieces. They are drawn together if they come within a refresh, and a flood stays paced. */
    @Test(timeout = 60_000) fun whatFollowsAnUpdateAtOnceDoesNotWaitForARefresh() = terminal(400) {
        gated { gate, now ->
            val main = shadowOf(Looper.getMainLooper())
            var version = now.update.textVersion
            /** Whether the frame of the next update is asked for without a refresh. */
            suspend fun atOnce(): Boolean {
                screen.project(gate, now.copy(update = now.update.copy(textVersion = ++version)))
                main.idle()
                val asked = !(DIRTY.get(screen) as Boolean)
                if (!asked) main.idleFor(Duration.ofMillis(20))
                val limit = System.nanoTime() + 20_000_000_000L
                while (!settled()) {
                    check(System.nanoTime() < limit) { "its frame" }
                    main.idle()
                    yield()
                }
                return asked
            }
            // A refresh comes when its time has come, and not as soon as somebody waits for it.
            ShadowChoreographer.setPaused(true)
            try {
                repeat(2) {
                    main.idleFor(Duration.ofSeconds(1))
                    assertEquals(listOf(true, true, false, false, false), List(5) { atOnce() })
                }
            } finally {
                ShadowChoreographer.setPaused(false)
            }
        }
    }

    /** Shows the terminal in a view of a window. */
    private suspend fun Hand.shown(test: suspend (Activity, TerminalView) -> Unit) {
        val window = Robolectric.buildActivity(Activity::class.java).setup()
        val view = TerminalView(window.get(), null)
        try {
            session.controller.view = view
            view.setTerminalViewClient(session.controller)
            view.setTextSize(16)
            window.get().setContentView(view, FrameLayout.LayoutParams(600, 400))
            view.layout(0, 0, 600, 400)
            view.attachSession(session.session)
            test(window.get(), view)
        } finally {
            session.controller.view = null
            window.pause().stop().destroy()
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test(timeout = 60_000) fun outputIsDrawnOnceItsFrameIsHereAndNotBefore() = terminal(400) {
        shown { _, view ->
            val canvas = Canvas(Bitmap.createBitmap(600, 400, Bitmap.Config.ARGB_8888))
            until("the size of the view") { view.draw(canvas); screen.drawn?.terminalRows() == screen.rows && settled() }
            gated { gate, now ->
                view.draw(canvas)
                assertFalse(view.isDirty)
                val before = checkNotNull(screen.drawn)
                gate.part = CompletableDeferred()
                screen.project(gate, now.copy(update = now.update.copy(textVersion = now.update.textVersion + 1)))
                soon("a request") { gate.asked.size == 1 }
                assertFalse("what is there is drawn already", view.isDirty)
                gate.part.complete(Unit)
                soon("the frame") { settled() }
                assertTrue(view.isDirty)
                view.draw(canvas)
                assertTrue(checkNotNull(screen.drawn).stamp.frameId > before.stamp.frameId)
                assertFalse(gate.onMain)
            }
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test(timeout = 60_000) fun aWindowNobodySeesHasItsFrameWhenItIsBack() = terminal(400) {
        shown { activity, view ->
            val canvas = Canvas(Bitmap.createBitmap(600, 400, Bitmap.Config.ARGB_8888))
            until("the size of the view") { view.draw(canvas); screen.drawn?.terminalRows() == screen.rows && settled() }
            end()
            until("the end") { !session.session.isRunning }
            gated { gate, now ->
                // The way an activity that stops hides its window.
                activity.window.decorView.visibility = View.INVISIBLE
                until("a hidden window") { view.windowVisibility != View.VISIBLE }
                for (step in 1L..3L) {
                    screen.project(gate, now.copy(update = now.update.copy(textVersion = now.update.textVersion + step)))
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
                    yield()
                    assertTrue(settled())
                }
                assertEquals(0, gate.asked.size)
                // The application starts before its window shows.
                TerminalAlerts.onAppStarted()
                try {
                    soon("the frame") { gate.asked.size == 1 && settled() }
                    screen.project(gate, now)
                    soon("the next one") { gate.asked.size == 2 && settled() }
                } finally {
                    TerminalAlerts.resetVisibilityForTest()
                }
            }
        }
    }

    /** Reads the history in a view, with rows below that take more or fewer of them in a grid of another width. */
    private suspend fun Hand.reads(test: suspend (TerminalView, read: () -> String, settle: suspend (String) -> Unit) -> Unit) {
        all((1..20).joinToString("") { "\r\n$it " + "wide ".repeat(60) })
        shown { _, view ->
            val canvas = Canvas(Bitmap.createBitmap(600, 400, Bitmap.Config.ARGB_8888))
            fun exact(): Boolean {
                view.draw(canvas)
                return settled() && screen.drawn?.terminalRows() == screen.rows && screen.drawnRow == view.topRow
            }
            suspend fun settle(text: String) {
                val title = mark(text)
                until(title) { exact() && screen.title == title }
                assertTrue(exact())
            }
            settle("")
            view.setTopRow(-300)
            until("the history") { exact() }
            assertTrue(view.topRow == -300 && screen.drawnRow == -300)
            test(view, { screen.visibleText(view.topRow).lineSequence().first() }, ::settle)
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test(timeout = 60_000) fun aPinchOnTheOtherScreenLeavesTheHistoryWhereItWasRead() = terminal(400) {
        reads { view, read, settle ->
            val row = read()
            assertTrue(row, row.startsWith("line "))
            settle("\u001b[?1049h\u001b[Hfull")
            for (size in listOf(18, 23, 12)) {
                view.setTextSize(size)
                settle("")
            }
            assertTrue(screen.isAlternateBufferActive && view.topRow == 0)
            settle("\u001b[?1049l")
            assertEquals(row, read())
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test(timeout = 60_000) fun sizesFasterThanTheEngineLeaveTheHistoryWhereItIsRead() = terminal(400) {
        reads { view, read, settle ->
            val row = read()
            // The last move is right before the first size, over lines that every size wraps in another way.
            view.setTopRow(0)
            view.setTopRow(-20)
            settle("")
            view.setTopRow(-300)
            for (round in 1..3) {
                // As with a keyboard that comes up: every refresh has another size, and no answer is awaited.
                for (size in listOf(17, 18, 19, 20, 21, 22, 23, 21, 19, 17, 15, 13, 14, 16)) view.setTextSize(size)
                settle("")
                assertEquals("round $round", row, read())
            }
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test(timeout = 60_000) fun aReaderWhoseRowsAreAllOnTheScreenFollowsOutputAgain() = terminal(400) {
        reads { view, _, settle ->
            view.setTopRow(-2)
            settle("")
            assertEquals(-2, view.topRow)
            val rows = screen.rows
            view.setTextSize(10)
            settle("")
            assertTrue("${screen.rows} rows", screen.rows > rows + 2)
            settle("\r\nmore".repeat(5))
            assertEquals(0, view.topRow)
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test(timeout = 60_000) fun aMoveWhileASizeIsOnItsWayCounts() = terminal(400) {
        reads { view, read, settle ->
            // The engine has another grid before it hears of the move, which counts the rows of the last one.
            assertEquals("line 201", read())
            view.setTextSize(20)
            view.setTopRow(-310)
            settle("")
            assertEquals("line 191", read())
            // So does one that follows a size which is done, though the engine still has the place from before that.
            view.setTextSize(18)
            settle("")
            assertEquals("line 191", read())
            view.setTextSize(22)
            view.setTopRow(view.topRow - 10)
            settle("")
            assertEquals("line 181", read())
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
            settle("")
            assertEquals("line 181", read())
            // It knows nothing of a reader who only starts then.
            view.setTopRow(0)
            settle("")
            view.setTextSize(12)
            view.setTopRow(-100)
            settle("")
            assertEquals(-100, view.topRow)
        }
    }

    /** What a view draws, looked at as pixels: the rows of its present grid that anything is on. */
    private inner class Paper(val hand: Hand, val view: TerminalView) {
        val bitmap: Bitmap = Bitmap.createBitmap(700, 700, Bitmap.Config.ARGB_8888)
        fun draw(): List<Int> {
            bitmap.eraseColor(0)
            view.draw(Canvas(bitmap))
            val line = IntArray(bitmap.width)
            fun ink(y: Int): Boolean {
                bitmap.getPixels(line, 0, line.size, 0, y, line.size, 1)
                return line.any { it != 0 }
            }
            return (0 until hand.screen.rows).filter { row ->
                (view.framePointY(0.0, row) + 3 until view.framePointY(0.0, row + 1) - 3).any(::ink)
            }
        }
        /** The text of the row that is drawn as [row] of the present grid, by the frame a touch would name. */
        fun text(row: Int): String {
            val frame = checkNotNull(hand.screen.drawn)
            return frame.line(view.frameRowAt(frame, view.framePointY(0.0, row) + 5f)).text()
        }
        fun height(rows: Int) = view.layout(0, 0, 600, view.getHeightForTerminalRows(rows) + 1)
        private var held = false
        /** No frame is asked for until [release]. The engine goes on. */
        fun hold() {
            check(hand.settled())
            FETCHING.set(hand.screen, true)
            held = true
        }
        /**
         * Changes nothing without [hold]. A frame may be on its way then, and the screen reads only one at a time: with
         * another beside it both can break, which ends the session.
         */
        fun release() {
            if (!held) return
            held = false
            FETCHING.set(hand.screen, false)
            hand.screen.scroll(view.bindingGeneration, 0, 0f)
        }
        /** The frame that was held back or is on its way is drawn, without much time gone by. */
        suspend fun arrive() {
            release()
            soon("the present grid", 2) { draw(); hand.settled() && hand.screen.isGridDrawn() }
        }
        suspend fun settled() = until("the frame of ${hand.screen.rows} rows") {
            draw()
            hand.settled() && hand.screen.drawn?.terminalRows() == hand.screen.rows && hand.screen.drawnRow == view.topRow
        }
    }
    private suspend fun Hand.paper(test: suspend Paper.() -> Unit) = shown { _, view ->
        Paper(this, view).run { settled(); height(20); settled(); test() }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test(timeout = 60_000) fun everyHeightOnTheWayShowsTheLastRowsWhereTheyWillBe() = terminal(400) {
        paper {
            for (rows in (19 downTo 8) + (9..20) + listOf(14, 20, 11, 12, 20)) {
                height(rows)
                assertEquals("$rows", (0 until rows).toList(), draw())
                assertFalse("a frame of $rows rows cannot be here", screen.drawn?.terminalRows() == rows)
                assertEquals("line 400", text(rows - 1))
                settled()
                assertEquals((0 until rows).toList(), draw())
                assertEquals("line 400", text(rows - 1))
            }
            // After a rest no rows above the screen are here. The last ones wait for them at the top.
            height(12)
            settled()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            all("\r\nline 401")
            settled()
            height(14)
            assertEquals((0 until 12).toList(), draw())
            assertEquals("line 401", text(11))
            settled()
            assertEquals("line 401", text(13))
            height(20)
            settled()
            // A frame that came too late for its own height is drawn at the next one, and is what a touch names.
            height(15)
            until("a frame that is not drawn") {
                screen.frame(view.bindingGeneration, 0, 0f)?.terminalRows() == 15
            }
            height(12)
            draw()
            assertEquals(15, screen.drawn?.terminalRows())
            assertEquals("line 401", text(11))
            height(20)
            settled()
            // No frame comes between two sizes.
            for (rows in 19 downTo 8) {
                height(rows)
                assertEquals((0 until rows).toList(), draw())
                assertEquals("line 401", text(rows - 1))
            }
            settled()
            // Empty rows below the cursor go first, and none come back from the history.
            all("\u001b[2J\u001b[3Hprompt")
            settled()
            for (rows in listOf(5, 12, 2 + 2, 20)) {
                height(rows)
                assertEquals("$rows", listOf(2), draw())
                settled()
                assertEquals("$rows", listOf(2), draw())
            }
            // One that a program leaves below what it drew under its cursor goes with its screen.
            all("\u001b[2J\u001b[H" + (1..18).joinToString("") { "row $it\r\n" } + "status\r\n\u001b[4A")
            settled()
            for (rows in 19 downTo 8) {
                height(rows)
                draw()
                assertEquals("$rows", "status", text(rows - 2))
                settled()
                assertEquals("$rows", "status", text(rows - 2))
            }
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test(timeout = 60_000) fun everyHeightOnTheWayShowsTheRowsThatAreRead() = terminal(400) {
        paper {
            // Far up, and where the frames have the last row as well.
            for (top in listOf(-100, -5)) {
                view.setTopRow(top)
                settled()
                var first = 400 - 19 + top
                for (rows in listOf(15, 8, 11, 20, 9, 20)) {
                    val before = screen.rows
                    height(rows)
                    val drawn = draw()
                    assertEquals((0 until minOf(rows, before)).toList(), drawn.take(before))
                    assertEquals("line $first", text(0))
                    // A finger that goes on moves these rows until the others are here.
                    view.setTopRow(view.topRow - 1)
                    first--
                    draw()
                    assertEquals("line $first", text(0))
                    settled()
                    assertEquals((0 until rows).toList(), draw())
                    assertEquals("line $first", text(0))
                }
            }
        }
    }

    /** A keyboard takes a dozen heights to come or to go, one with every refresh, and the engine follows when it can. */
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test(timeout = 60_000) fun aKeyboardThatComesAndGoesLeavesTheRowsThatAreRead() = terminal(400) {
        paper {
            for (top in listOf(-100, -15, -3)) {
                view.setTopRow(top)
                settled()
                val first = "line ${400 - 19 + top}"
                assertEquals(first, text(0))
                for (round in 1..12) for (heights in listOf(19 downTo 8, 9..20)) {
                    for (rows in heights) {
                        height(rows)
                        draw()
                        assertEquals("round $round, $rows rows", first, text(0))
                        // Every other time the next height comes before anything of this one.
                        if (round % 2 == 0) shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
                        draw()
                        assertEquals("round $round, $rows rows", first, text(0))
                    }
                    settled()
                    assertEquals("round $round", first, text(0))
                    if (heights.last == 20) assertEquals("round $round", top, view.topRow)
                }
            }
            // A frame that comes with another count of the rows than it was asked for with is not cut by that.
            val first = text(0)
            gated { gate, now ->
                val reading = checkNotNull(now.update.reading)
                gate.asked.clear()
                screen.project(gate, now.copy(update = now.update.copy(reading = reading.copy(row = reading.row - 1),
                    historyGeneration = now.update.historyGeneration + 1)))
                assertEquals(-4, view.topRow)
                until("the frame") { gate.asked.isNotEmpty() && hand.settled() }
                draw()
                assertEquals(first, text(0))
                height(19)
                draw()
                assertEquals(first, text(0))
            }
        }
    }

    /** It was asked for at one height and is made at another, where the same count names other rows. */
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test(timeout = 60_000) fun aFrameWithoutTheRowsThatAreReadTakesNobodysPlace() = terminal(400) {
        paper {
            // The other way round the view is at the last row by then.
            for ((before, after, top, there, line) in listOf(listOf(20, 8, -100, -112, 281), listOf(8, 20, -12, 0, 381))) {
                height(before)
                // The handle of the terminal is back with this, after a gate.
                all()
                view.setTopRow(top)
                settled()
                // The engine has heard of that, and no rows above the screen are asked for any more.
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
                all()
                settled()
                assertEquals("line $line", text(0))
                gated { gate, now ->
                    val first = CompletableDeferred<Unit>()
                    gate.part = first
                    screen.project(gate, now)
                    until("the request") { gate.asked.size == 1 }
                    assertEquals(top to 0u, gate.asked.single().run { firstRow to extraRows })
                    height(after)
                    until("the engine and the view have the size") { view.topRow == there }
                    // The next one waits as well.
                    val next = CompletableDeferred<Unit>()
                    gate.part = next
                    screen.project(gate, now.copy(update = STATE.get(screen) as VtEngineUpdate))
                    first.complete(Unit)
                    until("the frame of before, and another request") { gate.asked.size == 2 }
                    assertEquals((0 until 8).toList(), draw())
                    assertEquals("line $line", text(0))
                    assertFalse(screen.isGridDrawn())
                    // Nothing more comes from the far end after that one.
                    next.complete(Unit)
                    until("the last frame") { hand.settled() }
                    assertEquals((0 until after).toList(), draw())
                    assertTrue(screen.isGridDrawn())
                    assertEquals("line $line", text(0))
                    assertEquals("line ${line + after - 1}", text(after - 1))
                }
            }
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test(timeout = 60_000) fun anotherTextSizeOrWidthKeepsThePictureUntilItsRowsAreHere() = terminal(400) {
        all("\r\n" + "wide ".repeat(30))
        paper {
            for (size in listOf(18, 22, 13, 16)) {
                draw()
                val before = bitmap.copy(Bitmap.Config.ARGB_8888, false)
                val width = view.mRenderer.fontWidth
                val columns = screen.columns
                view.setTextSize(size)
                draw()
                assertFalse(columns == screen.columns)
                assertTrue("nothing of it changes", before.sameAs(bitmap))
                assertEquals(7, view.frameColumnAt(checkNotNull(screen.drawn), width * 7.5f))
                settled()
                assertFalse(before.sameAs(bitmap))
                assertEquals(7, view.frameColumnAt(checkNotNull(screen.drawn), view.mRenderer.fontWidth * 7.5f))
            }
            // However many sizes there are before a frame, it is drawn as it was.
            draw()
            val before = bitmap.copy(Bitmap.Config.ARGB_8888, false)
            for (size in 8..34) view.setTextSize(size)
            draw()
            assertTrue(before.sameAs(bitmap))
            settled()
            for ((width, height) in listOf(300 to 600, 650 to 250, 600 to 400)) {
                view.layout(0, 0, width, height)
                assertTrue(draw().isNotEmpty())
                settled()
            }
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test(timeout = 60_000) fun aHeightThatIsBackBeforeAFrameShowsAWholeScreenAgain() = terminal(400) {
        paper {
            val rows = screen.rows
            // From far up straight to the last rows, which no frame has yet.
            view.setTopRow(-200)
            settled()
            height(rows - 6)
            view.mokeScrollToBottom()
            assertEquals((0 until rows - 6).toList(), draw())
            settled()
            assertEquals("line 400", text(rows - 7))
            height(rows)
            settled()
            gated { gate, now ->
                for (other in listOf(rows - 6, rows + 6)) {
                    screen.project(gate, now)
                    draw()
                    height(other)
                    draw()
                    height(rows)
                    // The engine has counted its rows anew for each, and nothing has come of that yet.
                    val generation = now.update.historyGeneration + 2
                    screen.project(gate, now.copy(update = now.update.copy(historyGeneration = generation)))
                    assertEquals((0 until rows).toList(), draw())
                    assertEquals("line 400", text(rows - 1))
                }
            }
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test(timeout = 60_000) fun anotherSizeLeavesNothingOfAScreenThatWasLeft() = terminal(400) {
        paper {
            val rows = screen.rows
            gated { gate, now ->
                val update = now.update
                val other = update.copy(alternate = true, screenEpoch = update.screenEpoch + 1, history = 0, shift = 0)
                val reset = update.copy(screenEpoch = update.screenEpoch + 1, historyGeneration = update.historyGeneration + 1)
                for (next in listOf(other, reset, update.cleared())) {
                    for (size in listOf(rows - 3, rows + 3)) {
                        screen.project(gate, now)
                        height(size)
                        // There are rows above the screen, and it is about to show some.
                        assertEquals((0 until size).toList(), draw())
                        screen.project(gate, now.copy(update = next))
                        assertTrue(view.isDirty)
                        for (another in listOf(size, rows, rows - 1, rows + 1, rows)) {
                            height(another)
                            assertEquals(emptyList<Int>(), draw())
                            assertNull(screen.drawn)
                            assertEquals("", screen.visibleText(view.topRow))
                        }
                    }
                    // Without another size what is there stays until the next frame, and no row comes with it.
                    screen.project(gate, now)
                    assertEquals((0 until rows).toList(), draw())
                    assertEquals("line 400", text(rows - 1))
                    val picture = bitmap.copy(Bitmap.Config.ARGB_8888, false)
                    screen.project(gate, now.copy(update = next))
                    draw()
                    assertTrue(picture.sameAs(bitmap))
                    height(rows + 3)
                    assertEquals(emptyList<Int>(), draw())
                    height(rows)
                    assertEquals(emptyList<Int>(), draw())
                }
                screen.project(gate, now)
                height(rows - 3)
                assertFalse(draw().isEmpty())
                screen.detachView(view.bindingGeneration)
                assertEquals(emptyList<Int>(), draw())
            }
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test(timeout = 60_000) fun aClearedHistoryIsGoneWhateverComesLate() = terminal(400) {
        shadowOf(app.getSystemService(AccessibilityManager::class.java)).setEnabled(true)
        paper {
            height(14)
            settled()
            val lines = { screen.drawn?.run { (firstRow() until firstRow() + rowCount()).map { line(it).text() } }.orEmpty() }
            // The frame is of before, and comes only after the news.
            gated { gate, now ->
                screen.project(gate, now)
                val wait = CompletableDeferred<Unit>()
                gate.confirm = wait
                gate.asked.clear()
                screen.project(gate, now)
                until("the request") { gate.asked.size == 1 }
                assertTrue(view.contentDescription.contains("line 400"))
                gate.part = CompletableDeferred()
                // As much output came right after it as there was history.
                val version = now.update.textVersion + 1
                screen.project(gate, now.copy(update = now.update.copy(textVersion = version, cleared = version)))
                wait.complete(Unit)
                until("another request") { gate.asked.size == 2 }
                draw()
                assertFalse(screen.isGridDrawn())
                assertEquals(TerminalEngine.NOT_DRAWN, screen.drawnRow)
                assertEquals("", screen.visibleText(0))
                view.describeContent()
                assertEquals("", view.contentDescription.toString())
                height(17)
                assertEquals(emptyList<Int>(), draw())
                gate.part.cancel()
            }
            // The same for real, with sizes on the way.
            height(14)
            settled()
            assertEquals("line 387", lines().first())
            val title = mark("\u001b[3J")
            var rows = 14
            until(title) {
                height(if (rows == 14) 20 else 14)
                rows = screen.rows
                draw()
                if ((STATE.get(screen) as VtEngineUpdate).cleared > 0)
                    assertTrue(lines().toString(), lines().all { it.isEmpty() || it.removePrefix("line ").toInt() >= 387 })
                screen.title == title
            }
            height(20)
            settled()
            assertEquals(0, screen.screen.activeTranscriptRows)
            assertTrue(lines().contains("line 400"))
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test(timeout = 60_000) fun theOtherScreenIsCutAsAWholeGrid() = terminal(400) {
        paper {
            // The last five rows are a colour and no text, and the cursor is far above.
            all("\u001b[?1049h\u001b[2J" + (1..15).joinToString("") { "\u001b[$it;1Hrow $it" } +
                "\u001b[44m" + (16..20).joinToString("") { "\u001b[$it;1H\u001b[K" } + "\u001b[m\u001b[2;1H")
            settled()
            assertEquals((0 until 20).toList(), draw())
            height(10)
            assertEquals((0 until 10).toList(), draw())
            assertEquals("row 11", text(0))
            height(6)
            assertEquals((0 until 6).toList(), draw())
            assertEquals("row 15", text(0))
            height(20)
            assertEquals((0 until 20).toList(), draw())
            assertEquals("row 1", text(0))
            height(24)
            assertEquals((0 until 20).toList(), draw())
            assertEquals("row 1", text(0))
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test(timeout = 60_000) fun aPressBesideAnEarlierFrameNamesNoRow() = terminal(400) {
        paper {
            all("\u001b[?1049h\u001b[2J\u001b[1;1Hword")
            height(12)
            settled()
            fun presses(row: Int, x: Float = 5f): Long {
                val before = screen.presses
                val event = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, x, view.framePointY(0.0, row) + 5f, 0)
                try { session.controller.onLongPress(event) } finally { event.recycle() }
                return screen.presses - before
            }
            assertEquals(1, presses(11))
            height(16)
            assertEquals(listOf(0), draw())
            assertEquals(1, presses(0))
            assertEquals(1, presses(11))
            assertEquals(0, presses(12))
            settled()
            assertEquals(1, presses(12))
            // A narrower grid leaves columns empty.
            val width = view.mRenderer.fontWidth * (screen.columns - 1)
            view.setTextSize(24)
            settled()
            view.setTextSize(16)
            draw()
            assertTrue(view.mRenderer.fontWidth * screen.columns > width)
            view.layout(0, 0, 690, view.height)
            draw()
            assertEquals(1, presses(0))
            assertEquals(0, presses(0, 688f))
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test(timeout = 60_000) fun aSizeWhoseFrameCannotBeMadeShowsNoOtherOne() = terminal(400) {
        paper {
            hold()
            height(17)
            assertEquals((0 until 17).toList(), draw())
            until("the engine has the size") { (STATE.get(screen) as VtEngineUpdate).historyGeneration > screen.drawn!!.historyGeneration() }
            val handle = checkNotNull(app.kernelHost.start().terminal(checkNotNull(session.transport.root)))
            try {
                val gate = Gate(handle)
                gate.refuse = { true }
                val now = hand.last(handle)
                screen.project(gate, now)
                assertEquals((0 until 17).toList(), draw())
                release()
                until("a refusal") { gate.asked.size >= 2 && hand.settled() }
                assertEquals(emptyList<Int>(), draw())
                assertNotNull(ShadowToast.getTextOfLatestToast())
            } finally {
                handle.close()
            }
        }
    }

    /** What a finger or a mouse does on a view, in rows and columns of its grid. */
    private inner class Pointer(val paper: Paper, private val source: Int = InputDevice.SOURCE_TOUCHSCREEN) {
        private var began = 0L
        // What measures the speed of a finger is used again, and takes no times that are earlier than another test's.
        init {
            val ahead = touched + 1000 - SystemClock.uptimeMillis()
            if (ahead > 0) shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ahead))
        }
        /** Where the view begins on the screen. Rows are those that it has at 0. */
        var top = 0f
        fun at(action: Int, row: Double, column: Int = 2, axis: Float = 0f) {
            touched = maxOf(touched, SystemClock.uptimeMillis())
            if (action == MotionEvent.ACTION_DOWN) began = SystemClock.uptimeMillis()
            val view = paper.view
            val mouse = source == InputDevice.SOURCE_MOUSE
            val pointer = MotionEvent.PointerProperties().apply {
                id = 0
                toolType = if (mouse) MotionEvent.TOOL_TYPE_MOUSE else MotionEvent.TOOL_TYPE_FINGER
            }
            val place = MotionEvent.PointerCoords().apply {
                x = view.mRenderer.fontWidth * (column - 0.5f)
                y = view.framePointY(0.0, 0) + ((row - 0.5) * view.mRenderer.fontLineSpacing).toFloat()
                setAxisValue(MotionEvent.AXIS_VSCROLL, axis)
            }
            val buttons = if (mouse && action != MotionEvent.ACTION_UP) MotionEvent.BUTTON_PRIMARY else 0
            val event = MotionEvent.obtain(began, SystemClock.uptimeMillis(), action, 1, arrayOf(pointer), arrayOf(place),
                0, buttons, 1f, 1f, 0, 0, source, 0)
            event.offsetLocation(0f, -top)
            try {
                if (action == MotionEvent.ACTION_SCROLL) view.onGenericMotionEvent(event) else view.onTouchEvent(event)
            } finally { event.recycle() }
        }
        /** Moves from [from] by [rows], the first at once and one every 8 ms, and lets go after a rest or in full swing. */
        suspend fun swipe(from: Double, rows: Int, fling: Boolean = false, moved: suspend () -> Unit = {}) {
            at(MotionEvent.ACTION_DOWN, from)
            for (step in 1..kotlin.math.abs(rows)) {
                if (step > 1) refresh(8)
                at(MotionEvent.ACTION_MOVE, from + if (rows > 0) step else -step)
            }
            if (fling) at(MotionEvent.ACTION_UP, from + rows)
            moved()
            if (fling) return
            repeat(10) {
                refresh()
                at(MotionEvent.ACTION_MOVE, from + rows)
            }
            at(MotionEvent.ACTION_UP, from + rows)
            stop()
        }
        /** Nothing moves by itself, as after a rest. What measures the speed here still counts what was before that. */
        fun stop() = (MOTION.get(paper.view) as ScrollMotion).cancel()
        fun refresh(millis: Long = 16) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis))
            paper.draw()
        }
    }

    /** On paper, with refreshes that come when the test's clock gets there, not all at once. */
    private suspend fun Hand.timed(test: suspend Paper.() -> Unit) {
        val paused = ShadowChoreographer.isPaused()
        val delay = ShadowChoreographer.getFrameDelay()
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        try { paper(test) } finally {
            ShadowChoreographer.setPaused(paused)
            ShadowChoreographer.setFrameDelay(delay)
        }
    }

    /** What a program that reads the mouse gets of [act], after everything has come to rest. */
    private suspend fun Paper.heard(pointer: Pointer, act: suspend () -> Unit): List<String> {
        act()
        arrive()
        repeat(40) { pointer.refresh() }
        return hand.mouse(::until)
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test(timeout = 60_000) fun aSwipeRightAfterAnotherSizeReachesTheProgramWhole() = terminal(400) {
        timed {
            all("\u001b[?1049h\u001b[?1000h\u001b[?1006h\u001b[2J" + (1..20).joinToString("") { "\u001b[$it;1Hrow $it" })
            height(16)
            settled()
            hand.mouse(::until)
            val finger = Pointer(this)
            for ((rows, fling) in listOf(-5 to false, 7 to false, -11 to false, -4 to true, 5 to true)) {
                val from = if (rows < 0) 14.0 else 3.0
                val usual = heard(finger) { finger.swipe(from, rows, fling) }
                if (fling) assertTrue("$usual", usual.size > kotlin.math.abs(rows))
                else assertEquals(kotlin.math.abs(rows), usual.size)
                assertEquals(setOf(if (rows < 0) "65;2;14M" else "64;2;3M"), usual.toSet())
                height(20)
                settled()
                hold()
                height(16)
                draw()
                val generation = screen.screen.historyGeneration
                val waited = heard(finger) {
                    finger.swipe(from, rows, fling) {
                        // The engine takes the size over only now.
                        soon("the size", 2) { screen.screen.historyGeneration != generation }
                        assertFalse(screen.isGridDrawn())
                        assertEquals("", hand.sent())
                        arrive()
                    }
                }
                assertEquals("$rows $fling", usual, waited)
            }
            // What nobody expects any more does not go out: after a long wait, or on a screen that was cleared.
            all("\u001b[?1049l")
            for (late in listOf(true, false)) for (fling in listOf(true, false)) {
                height(20)
                all("\r\nmore".repeat(30))
                settled()
                hold()
                height(16)
                draw()
                assertEquals(emptyList<String>(), heard(finger) {
                    finger.swipe(14.0, -9, fling) {
                        if (late) shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300)) else {
                            val title = hand.mark("\u001b[2J\u001b[3J\u001b[Hother")
                            soon(title, 2) { screen.title == title }
                        }
                        arrive()
                    }
                })
            }
            // The finger that is still down goes on with what it does then.
            hold()
            height(20)
            draw()
            assertEquals(List(3) { "65;2;17M" }, heard(finger) {
                finger.at(MotionEvent.ACTION_DOWN, 17.0)
                for (step in 1..4) {
                    finger.refresh(8)
                    finger.at(MotionEvent.ACTION_MOVE, 17.0 - step)
                }
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
                arrive()
                for (step in 5..7) {
                    finger.refresh()
                    finger.at(MotionEvent.ACTION_MOVE, 17.0 - step)
                }
                repeat(10) {
                    finger.refresh()
                    finger.at(MotionEvent.ACTION_MOVE, 10.0)
                }
                finger.at(MotionEvent.ACTION_UP, 10.0)
            })
            // Arrow keys know no cells and do not wait.
            all("\u001b[?1049h\u001b[?1000l")
            hold()
            height(16)
            draw()
            finger.swipe(14.0, -5)
            assertFalse(screen.isGridDrawn())
            assertEquals(5, hand.arrows(::until))
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test(timeout = 60_000) fun aFlingEndsWithTheScreenItWasMeantFor() = terminal(400) {
        timed {
            val finger = Pointer(this)
            for (bye in listOf("", "\u001b[2J\u001b[3J\u001b[Hother", "\u001b[?1049h", "\u001bc\u001b[?1000h\u001b[?1006h")) {
                all("\u001b[?1049l\u001b[?1000h\u001b[?1006h" + "\r\nmore".repeat(30))
                settled()
                hand.mouse(::until)
                finger.swipe(14.0, -4, true) {
                    finger.refresh()
                    finger.refresh()
                }
                // What is still in a queue goes as well.
                soon("the first of it", 1) { hand.sent().isNotEmpty() }
                val title = hand.mark(bye)
                soon(title, 1) { screen.title == title }
                // What had gone out by then may still be on its way.
                val before = hand.mouse { word, there -> soon(word, 1, there) }
                assertTrue("$before", before.isNotEmpty())
                val after = heard(finger) {}
                assertEquals("$bye: $after", bye.isEmpty(), after.isNotEmpty())
            }
            // A touch before all that waited has gone out only stops that, also if nothing moves by itself.
            hold()
            height(16)
            draw()
            assertEquals(emptyList<String>(), heard(finger) {
                finger.at(MotionEvent.ACTION_DOWN, 15.0)
                finger.at(MotionEvent.ACTION_MOVE, 2.0)
                finger.at(MotionEvent.ACTION_UP, 2.0)
                finger.stop()
                arrive()
                finger.at(MotionEvent.ACTION_DOWN, 4.0)
                finger.at(MotionEvent.ACTION_UP, 4.0)
            })
        }
    }

    /** A keyboard comes or goes in a dozen refreshes, one height each, and the finger is on the way meanwhile. */
    private suspend fun Pointer.through(heights: List<Int>, from: Double, rows: Int, down: Int, moves: Int = 12, up: Boolean = true) {
        for (step in 0 until maxOf(heights.size, down + moves + 1)) {
            heights.getOrNull(step)?.let(paper::height)
            if (step == down) at(MotionEvent.ACTION_DOWN, from)
            if (step - down in 1..moves) at(MotionEvent.ACTION_MOVE, from + rows.toDouble() * (step - down) / moves)
            refresh()
            yield()
            // The engine is as slow as the machine is busy, and the test's clock does not know.
            if (step == heights.size + 1) soon("the last height", 1) { paper.draw(); paper.hand.screen.isGridDrawn() }
        }
        if (!up) return
        repeat(10) {
            at(MotionEvent.ACTION_MOVE, from + rows)
            refresh()
        }
        at(MotionEvent.ACTION_UP, from + rows)
        stop()
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test(timeout = 60_000) fun aFingerGoesOnWhileAKeyboardComesOrGoes() = terminal(400) {
        timed {
            val screenful = "\u001b[2J" + (1..20).joinToString("") { "\u001b[$it;1Hrow $it" }
            all("\u001b[?1049h\u001b[?1000h\u001b[?1006h$screenful")
            settled()
            hand.mouse(::until)
            var keyboards = 0
            session.controller.onKeyboardRequest = { keyboards++; false }
            val finger = Pointer(this)
            val (shut, open) = (20 downTo 9).toList() to (9..20).toList()
            for ((heights, start) in listOf(shut to 7.0, open to 7.0)) for (rows in listOf(5, -5)) for (down in listOf(0, 4, 9, 11)) {
                height(heights.first())
                settled()
                hand.mouse(::until)
                val cell = if (rows > 0) "64;2;7M" else "65;2;7M"
                assertEquals("$heights $down", List(5) { cell }, heard(finger) { finger.through(heights, start, rows, down) })
            }
            // A program may turn the mouse off and on for each of them.
            height(20)
            settled()
            assertEquals(List(5) { "65;2;7M" }, heard(finger) {
                finger.at(MotionEvent.ACTION_DOWN, 7.0)
                for (step in 1..5) {
                    if (step == 3) all("\u001b[?1006l\u001b[?1000l\u001b[H\u001b[?1000h\u001b[?1006h")
                    finger.at(MotionEvent.ACTION_MOVE, 7.0 - step)
                    finger.refresh()
                }
                finger.at(MotionEvent.ACTION_UP, 2.0)
                finger.stop()
            })
            // One that is over before the keyboard is counts as well.
            height(20)
            settled()
            assertEquals(List(5) { "65;2;7M" }, heard(finger) {
                finger.at(MotionEvent.ACTION_DOWN, 7.0)
                for (step in 1..5) {
                    height(20 - step)
                    finger.at(MotionEvent.ACTION_MOVE, 7.0 - step)
                    finger.refresh()
                }
                finger.at(MotionEvent.ACTION_UP, 2.0)
                finger.stop()
                for (rows in 14 downTo 9) {
                    height(rows)
                    finger.refresh()
                }
            })
            // And one that is over before any of it has gone out.
            height(20)
            settled()
            assertEquals(List(4) { "65;2;7M" }, heard(finger) {
                finger.at(MotionEvent.ACTION_DOWN, 7.0)
                finger.at(MotionEvent.ACTION_MOVE, 3.0)
                finger.at(MotionEvent.ACTION_UP, 3.0)
                finger.stop()
                height(14)
            })
            // So does what came before the first of the heights, and all of it however long they take.
            height(20)
            settled()
            hold()
            assertEquals(List(5) { "64;2;7M" }, heard(finger) {
                finger.at(MotionEvent.ACTION_DOWN, 7.0)
                finger.at(MotionEvent.ACTION_MOVE, 7.4)
                height(19)
                finger.at(MotionEvent.ACTION_MOVE, 12.0)
                for (rows in 18 downTo 9) {
                    finger.refresh(30)
                    height(rows)
                }
                finger.refresh()
                arrive()
                finger.at(MotionEvent.ACTION_UP, 12.0)
                finger.stop()
            })
            // Where the keyboard is by then there was a pane, and not the last row, which is often no part of it.
            // What was the first row below the middle still is.
            for ((row, rows, there) in listOf(Triple(15.0, 9, 7), Triple(20.0, 9, 9), Triple(11.0, 10, 6))) {
                height(20)
                settled()
                assertEquals(List(5) { "65;2;${there}M" }, heard(finger) { finger.through((20 downTo rows).toList(), row, -5, 0) })
            }
            // A tap brings the keyboard, and a swipe right after it and near it is no second tap, also if none comes.
            for (heights in listOf(shut, emptyList())) {
                height(20)
                settled()
                val before = keyboards
                assertEquals("$heights", listOf("0;2;7M", "0;2;7m") + List(5) { "64;2;7M" }, heard(finger) {
                    finger.at(MotionEvent.ACTION_DOWN, 7.0)
                    finger.refresh()
                    finger.at(MotionEvent.ACTION_UP, 7.0)
                    repeat(4) { finger.refresh() }
                    finger.through(heights, 7.0, 5, 0)
                })
                assertEquals(before + 1, keyboards)
            }
            keyboards = 0
            // A tap is none any more, and a finger that rested for long still scrolls.
            height(20)
            settled()
            assertEquals(emptyList<String>(), heard(finger) {
                finger.at(MotionEvent.ACTION_DOWN, 7.0)
                height(15)
                finger.refresh()
                finger.at(MotionEvent.ACTION_UP, 7.0)
            })
            assertEquals(0, keyboards)
            assertEquals(List(5) { "64;2;7M" }, heard(finger) {
                finger.at(MotionEvent.ACTION_DOWN, 7.0)
                for (rows in shut) {
                    height(rows)
                    finger.refresh()
                }
                arrive()
                repeat(60) { finger.refresh() }
                finger.through(emptyList(), 7.0, 5, -1)
            })
            assertFalse(view.isSelectingText)
            // Arrow keys do not wait, and none is lost or sent twice.
            all("\u001b[?1000l")
            for (rows in listOf(5, -5)) {
                height(20)
                settled()
                hand.mouse(::until)
                finger.through(shut, 7.0, rows, 2)
                assertEquals(5, hand.arrows(::until))
            }
            // The history follows the finger in rows, too.
            all("\u001b[?1049l")
            height(20)
            view.setTopRow(-100)
            settled()
            finger.through(shut, 7.0, 5, 3)
            settled()
            assertEquals("line ${281 - 5}", text(0))
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test(timeout = 60_000) fun aFewPixelsMoreEndNoTouch() = terminal(400) {
        timed {
            all("\u001b[?1049h\u001b[?1002h\u001b[?1006h\u001b[2J" + (1..20).joinToString("") { "\u001b[$it;1Hrow $it" })
            settled()
            hand.mouse(::until)
            var pixels = 0
            fun taller() {
                val rows = screen.rows
                view.layout(0, 0, 600, view.getHeightForTerminalRows(20) + 1 + ++pixels)
                assertEquals(rows, screen.rows)
            }
            val finger = Pointer(this)
            val mouse = Pointer(this, InputDevice.SOURCE_MOUSE)
            assertEquals(List(5) { "65;2;14M" }, heard(finger) {
                finger.at(MotionEvent.ACTION_DOWN, 14.0)
                for (row in 13 downTo 9) {
                    taller()
                    finger.at(MotionEvent.ACTION_MOVE, row.toDouble())
                    finger.refresh()
                }
                finger.at(MotionEvent.ACTION_UP, 9.0)
                finger.stop()
            })
            assertEquals(listOf("0;2;4M", "0;2;4m"), heard(finger) {
                finger.at(MotionEvent.ACTION_DOWN, 4.0)
                taller()
                finger.at(MotionEvent.ACTION_UP, 4.0)
            })
            assertEquals(listOf("0;2;5M", "32;5;7M", "0;5;7m"), heard(mouse) {
                mouse.at(MotionEvent.ACTION_DOWN, 5.0)
                taller()
                mouse.at(MotionEvent.ACTION_MOVE, 7.0, 5)
                taller()
                mouse.at(MotionEvent.ACTION_UP, 7.0, 5)
            })
        }
    }

    /** The finger rests, and the view goes away under it. */
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test(timeout = 60_000) fun aViewThatMovesUnderAFingerDoesNotScroll() = terminal(400) {
        timed {
            all("\u001b[?1049h\u001b[?1000h\u001b[?1006h\u001b[2J" + (1..20).joinToString("") { "\u001b[$it;1Hrow $it" })
            settled()
            hand.mouse(::until)
            val finger = Pointer(this)
            assertEquals(emptyList<String>(), heard(finger) {
                finger.at(MotionEvent.ACTION_DOWN, 14.0)
                for (top in 1..12) {
                    finger.top = top * 10f
                    finger.at(MotionEvent.ACTION_MOVE, 14.0)
                    finger.refresh()
                }
                finger.top = 0f
                finger.at(MotionEvent.ACTION_CANCEL, 14.0)
            })
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test(timeout = 60_000) fun aMouseTellsAProgramOnlyOfCellsItHas() = terminal(400) {
        paper {
            all("\u001b[?1049h\u001b[?1002h\u001b[?1006h\u001b[2J" + (1..20).joinToString("") { "\u001b[$it;1Hrow $it" })
            settled()
            hand.mouse(::until)
            val finger = Pointer(this)
            val mouse = Pointer(this, InputDevice.SOURCE_MOUSE)
            var keyboards = 0
            session.controller.onKeyboardRequest = { keyboards++; false }
            fun tap() {
                finger.at(MotionEvent.ACTION_DOWN, 4.0)
                finger.at(MotionEvent.ACTION_UP, 4.0)
            }
            assertEquals(listOf("0;2;4M", "0;2;4m"), heard(finger) { tap() })
            assertEquals(1, keyboards)
            hold()
            height(16)
            draw()
            // A tap still asks for the keyboard. Nothing is sent later.
            assertEquals(emptyList<String>(), heard(finger) { tap() })
            assertEquals(2, keyboards)
            // Nor of one that aimed at the grid before.
            hold()
            height(20)
            draw()
            assertEquals(emptyList<String>(), heard(finger) {
                finger.at(MotionEvent.ACTION_DOWN, 4.0)
                arrive()
                assertTrue(screen.isGridDrawn())
                finger.at(MotionEvent.ACTION_UP, 4.0)
            })
            assertEquals(3, keyboards)
            assertEquals(listOf("0;2;4M", "0;2;4m"), heard(finger) { tap() })
            // Nor of one that aimed at what was there before the mouse went off, though it is on again.
            val replaced = "\u001b[?1006l\u001b[?1002l\u001b[4;1Hother\u001b[?1002h\u001b[?1006h"
            assertEquals(emptyList<String>(), heard(finger) {
                finger.at(MotionEvent.ACTION_DOWN, 4.0)
                all(replaced)
                finger.at(MotionEvent.ACTION_UP, 4.0)
            })
            // Nor does it select anything of what came instead by resting on it.
            var presses = 0
            view.setTerminalViewClient(object : TerminalViewClient by session.controller {
                override fun onLongPress(event: MotionEvent): Boolean { presses++; return true }
            })
            for (gone in listOf(false, true)) {
                finger.at(MotionEvent.ACTION_DOWN, 4.0)
                // Without the time that output takes to come: a long press is one after some of it.
                if (gone) view.onEngineControl(TerminalEngine.Control.MOUSE_OFF)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
                assertEquals(1, presses)
                finger.at(MotionEvent.ACTION_UP, 4.0)
            }
            view.setTerminalViewClient(session.controller)
            // The same if it is only known that something was missed.
            val handle = checkNotNull(app.kernelHost.start().terminal(checkNotNull(session.transport.root)))
            try {
                val now = hand.last(handle)
                assertEquals(emptyList<String>(), heard(finger) {
                    finger.at(MotionEvent.ACTION_DOWN, 4.0)
                    val missed = now.update.copy(encodingRevision = now.update.encodingRevision + 1, events = emptyList())
                    screen.project(handle, now.copy(gap = true, update = missed))
                    finger.at(MotionEvent.ACTION_UP, 4.0)
                    screen.project(handle, now)
                })
            } finally { handle.close() }
            assertEquals(listOf("0;2;4M", "0;2;4m"), heard(finger) { tap() })
            height(16)
            settled()
            // The press was before, and has an end where it was last.
            mouse.at(MotionEvent.ACTION_DOWN, 5.0)
            mouse.at(MotionEvent.ACTION_MOVE, 6.0, 4)
            hold()
            height(12)
            draw()
            assertEquals(listOf("0;2;5M", "32;4;6M", "0;4;6m"), heard(mouse) {
                mouse.at(MotionEvent.ACTION_MOVE, 7.0, 5)
                mouse.at(MotionEvent.ACTION_UP, 7.0, 5)
            })
            // One that begins on an earlier frame stays out as a whole.
            hold()
            height(16)
            draw()
            mouse.at(MotionEvent.ACTION_DOWN, 5.0)
            release()
            settled()
            assertEquals(emptyList<String>(), heard(mouse) {
                mouse.at(MotionEvent.ACTION_MOVE, 7.0, 5)
                mouse.at(MotionEvent.ACTION_UP, 7.0, 5)
            })
            assertEquals(listOf("0;2;5M", "32;5;7M", "0;5;7m"), heard(mouse) {
                mouse.at(MotionEvent.ACTION_DOWN, 5.0)
                mouse.at(MotionEvent.ACTION_MOVE, 7.0, 5)
                mouse.at(MotionEvent.ACTION_UP, 7.0, 5)
            })
            // Nor does it hear of a move over what it has cleared.
            all("\u001b[?1049l")
            settled()
            mouse.at(MotionEvent.ACTION_DOWN, 5.0)
            hold()
            val title = hand.mark("\u001b[3J")
            until(title) { screen.title == title }
            mouse.at(MotionEvent.ACTION_MOVE, 7.0, 5)
            release()
            settled()
            assertEquals(listOf("0;2;5M", "32;6;8M", "0;6;8m"), heard(mouse) {
                mouse.at(MotionEvent.ACTION_MOVE, 8.0, 6)
                mouse.at(MotionEvent.ACTION_UP, 8.0, 6)
            })
            // It does hear of the end, at the last cell that it heard of.
            all("\r\nmore".repeat(30))
            settled()
            mouse.at(MotionEvent.ACTION_DOWN, 5.0)
            hold()
            val again = hand.mark("\u001b[3J")
            until(again) { screen.title == again }
            mouse.at(MotionEvent.ACTION_UP, 7.0, 5)
            assertEquals(listOf("0;2;5M", "0;2;5m"), heard(mouse) {})
            // A press ends with whatever ends the touch.
            mouse.at(MotionEvent.ACTION_DOWN, 5.0)
            view.mokeCancelScroll()
            assertEquals(listOf("0;2;5M", "0;2;5m"), heard(mouse) { mouse.at(MotionEvent.ACTION_UP, 7.0, 5) })
            mouse.at(MotionEvent.ACTION_DOWN, 5.0)
            view.setTextSize(18)
            assertEquals(listOf("0;2;5M", "0;2;5m"), heard(mouse) {})
            view.setTextSize(16)
            settled()
            // A program that is gone hears of no end, and neither does the prompt that is there instead.
            for (bye in listOf("\u001b[?1002l\u001b[?1006l", "\u001b[?1049h", "\u001bc\u001b[?1002h\u001b[?1006h")) {
                all("\u001bc\u001b[?1002h\u001b[?1006h")
                settled()
                hand.mouse(::until)
                mouse.at(MotionEvent.ACTION_DOWN, 5.0)
                assertEquals(listOf("0;2;5M"), hand.mouse(::until))
                all(bye)
                mouse.at(MotionEvent.ACTION_UP, 5.0)
                hand.mouse(::until)
                assertEquals(bye, "", hand.raw)
            }
            // The wheel of a mouse turns where the pointer is, and not at all before the program has that cell.
            settled()
            assertEquals(listOf("64;3;4M", "64;3;4M"), heard(mouse) { mouse.at(MotionEvent.ACTION_SCROLL, 4.0, 3, 2f) })
            hold()
            height(12)
            draw()
            assertEquals(emptyList<String>(), heard(mouse) {
                mouse.at(MotionEvent.ACTION_SCROLL, 4.0, 3, 2f)
                mouse.refresh()
                mouse.at(MotionEvent.ACTION_SCROLL, 6.0, 8, 1f)
            })
            assertEquals(listOf("65;8;6M"), heard(mouse) { mouse.at(MotionEvent.ACTION_SCROLL, 6.0, 8, -1f) })
            // Nor does part of a notch count from one cell to another.
            hold()
            height(16)
            draw()
            assertEquals(emptyList<String>(), heard(mouse) {
                mouse.at(MotionEvent.ACTION_SCROLL, 4.0, 3, .75f)
                arrive()
                mouse.at(MotionEvent.ACTION_SCROLL, 6.0, 8, .25f)
            })
            assertEquals(listOf("64;8;6M"), heard(mouse) { mouse.at(MotionEvent.ACTION_SCROLL, 6.0, 8, .75f) })
        }
    }

    /** The same through a view: its touches ask for the rows, and handles stay with what it draws. */
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test(timeout = 60_000) fun aViewDrawsUnderTheFingerAndKeepsHandlesOnTheScreen(): Unit = runBlocking {
        val window = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = window.get()
        val controller = TerminalController(activity)
        shadowOf(activity.getSystemService(AccessibilityManager::class.java)).setEnabled(true)
        val view = TerminalView(activity, null)
        var told = 0
        view.mokeOnTopRowChanged = IntConsumer { told = it }
        val sample = (1..300).joinToString("\r\n") { "word $it" }
        val session = HostTerminalSession(PreviewTransport(activity, sample.toByteArray()), controller)
        val canvas = Canvas(Bitmap.createBitmap(600, 400, Bitmap.Config.ARGB_8888))
        val cursors = TerminalView::class.java.getDeclaredMethod("getTextSelectionCursorController")
            .apply { isAccessible = true }.invoke(view) as TextSelectionCursorController
        val end = TextSelectionCursorController::class.java.getDeclaredField("mEndHandle")
            .apply { isAccessible = true }.get(cursors) as TextSelectionHandleView
        val previousPaused = ShadowChoreographer.isPaused()
        val previousDelay = ShadowChoreographer.getFrameDelay()
        var y = 0f
        var began = 0L
        fun touch(action: Int, by: Float = 0f) {
            y = if (action == MotionEvent.ACTION_DOWN) by else y + by
            if (action == MotionEvent.ACTION_DOWN) began = SystemClock.uptimeMillis()
            val event = MotionEvent.obtain(began, SystemClock.uptimeMillis(), action, 100f, y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { view.onTouchEvent(event) } finally { event.recycle() }
        }
        try {
            controller.view = view
            view.setTerminalViewClient(controller)
            view.setTextSize(16)
            view.isFocusableInTouchMode = true
            activity.setContentView(view, FrameLayout.LayoutParams(600, 400))
            window.windowFocusChanged(true)
            view.layout(0, 0, 600, 400)
            view.attachSession(session)
            val screen = session.emulator as KernelScreen
            fun drawn(): VtFrame {
                view.draw(canvas)
                return checkNotNull(screen.drawn)
            }
            fun exact() = drawn().fraction() == view.viewportFraction() && screen.drawnRow == view.topRow
            until("the last word") {
                view.draw(canvas)
                screen.visibleText(0).contains("word 300") && !(FETCHING.get(screen) as Boolean)
            }
            assertEquals(screen.rows, drawn().stamp.rowCount)

            suspend fun slide(by: Float, moves: Int) {
                touch(MotionEvent.ACTION_DOWN, if (by > 0) 50f else 350f)
                var prompt = 0
                repeat(moves) {
                    // The rows for it are here before it comes, however busy the machine is. A frame without any around
                    // the screen may come last, though, and then it takes this move to ask for more.
                    var around = false
                    until("rows around the screen for move $it") {
                        around = drawn().run {
                            stamp.firstRow <= maxOf(firstRow() - 2, -historyDepth()) &&
                                stamp.firstRow + stamp.rowCount >= minOf(firstRow() + rowCount() + 2, terminalRows())
                        }
                        around || !(FETCHING.get(screen) as Boolean)
                    }
                    touch(MotionEvent.ACTION_MOVE, by)
                    if (around) {
                        prompt++
                        assertTrue("move $it", exact())
                    } else until("move $it") { exact() }
                    settle()
                }
                assertTrue("$prompt of $moves", prompt > moves * 3 / 4)
                // It rests before it lifts, so nothing goes on by itself.
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
                touch(MotionEvent.ACTION_MOVE)
                touch(MotionEvent.ACTION_UP)
            }
            slide(7f, 40)
            assertTrue("${view.topRow}", view.topRow < -5)

            // Others hear of the rows that are drawn, and of nothing that is still to come or was around them.
            fun heard(row: Int) {
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(row, told)
                assertEquals(screen.visibleText(row), view.contentDescription.toString())
                assertEquals(drawn().rowCount(), view.contentDescription.lines().size)
            }
            val first = view.topRow
            assertTrue(view.viewportFraction() > 0f)
            heard(first)
            drawn()
            assertFalse(view.isDirty)
            view.setTopRow(first)
            assertTrue("no frame comes that would have it drawn", view.isDirty)
            assertTrue(exact())
            heard(first)
            view.setTopRow(-200)
            drawn()
            assertEquals(first, screen.drawnRow)
            heard(first)
            until("the rows far away") { exact() }
            heard(-200)
            view.setTopRow(first)
            until("the way back") { exact() }

            val press = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, view.mRenderer.fontWidth * 2,
                view.getPointY(view.topRow + screen.rows - 6) + view.mRenderer.fontLineSpacing / 2f, 0)
            press.source = InputDevice.SOURCE_TOUCHSCREEN
            try { assertTrue(controller.onLongPress(press)) } finally { press.recycle() }
            until("handles") { drawn(); cursors.isActive && end.isShowing }
            // Refreshes come with the clock from here on, or an animation would run to its end within one call.
            ShadowChoreographer.setPaused(true)
            ShadowChoreographer.setFrameDelay(Duration.ofMillis(15))
            // Held past the edge without a move, it has the rows come up under it and stays on the last one drawn.
            fun atTheEnd() = exact() && drawn().run { selectionEndRow() == firstRow() + rowCount() - 1 }
            val edge = view.topRow
            end.touch(MotionEvent.ACTION_DOWN)
            cursors.updatePosition(end, 60, view.height + 40)
            until("rows under a finger that rests") { drawn(); view.topRow > edge + 3 }
            // Back over the rows it only selects, and after it lifts nothing moves either.
            fun still(message: String, y: Int?) {
                if (y != null) cursors.updatePosition(end, 60, y)
                val at = view.topRow to view.viewportFraction()
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
                assertEquals(message, at, view.topRow to view.viewportFraction())
            }
            still("back over the rows", view.height / 2)
            until("the row under the finger") { exact() && drawn().run { selectionEndRow() < firstRow() + rowCount() - 1 } }
            cursors.updatePosition(end, 60, view.height + 40)
            until("the last row again") { drawn(); view.topRow > edge + 6 }
            end.touch(MotionEvent.ACTION_UP)
            still("lifted past the edge", null)
            until("the end where it was let go") { atTheEnd() }
            // Up again it goes no farther than the start: there is nothing to select above it.
            end.touch(MotionEvent.ACTION_DOWN)
            cursors.updatePosition(end, 60, -40)
            until("the start") { drawn().run { firstRow() <= selectionStartRow() } }
            still("past the start", null)
            assertTrue(view.topRow > -screen.screen.activeTranscriptRows)
            cursors.updatePosition(end, 60, view.getPointY(view.topRow + screen.rows - 1) + 2)
            // Its frame has no rows around the screen and must not come after the next touch, which counts on them.
            until("the last row") {
                drawn().run {
                    selectionEndRow() >= firstRow() + screen.rows - 1 && selectionRevision() == screen.held?.revision
                } && !(FETCHING.get(screen) as Boolean)
            }
            ShadowChoreographer.setPaused(previousPaused)
            ShadowChoreographer.setFrameDelay(previousDelay)
            // Scrolled below the screen, it takes its handle along, though the frame still has its row.
            slide(7f, 30)
            until("the last move") { exact() }
            val below = drawn()
            assertTrue(below.selectionEndRow() >= below.firstRow() + below.rowCount())
            assertTrue(below.selectionEndRow() < below.stamp.firstRow + below.stamp.rowCount)
            assertFalse(end.isShowing)
        } finally {
            ShadowChoreographer.setPaused(previousPaused)
            ShadowChoreographer.setFrameDelay(previousDelay)
            view.dismissTextSelectionMode()
            session.dispose()
            window.pause().stop().destroy()
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test(timeout = 60_000) fun closingShiftBlocksTapsWhileKeepingScrollAndAlternateTopAligned() = terminal(400) {
        timed {
            val finger = Pointer(this)
            var keyboards = 0
            var links = 0
            session.controller.onKeyboardRequest = { keyboards++; false }
            session.controller.onLinkTapped = { links++ }

            // Full primary screen with links and mouse tracking.
            all("\u001b[2J" + (1..20).joinToString("") { "\u001b[$it;1Hhttps://example.com/$it" } +
                "\u001b[?1000h\u001b[?1006h")
            height(20)
            settled()
            hand.mouse(::until)
            val full = checkNotNull(screen.drawn)
            assertEquals(20, full.usedRows())

            // Draw with a smaller visible height so onDraw shifts the primary screen up.
            val clippedH = view.getHeightForTerminalRows(10)
            view.setMokeVisibleHeightPx(clippedH)
            draw()
            assertTrue(screen.isGridDrawn())

            // While shifted: mouse tap, plain/link tap, and long press are ignored.
            assertEquals(emptyList<String>(), heard(finger) {
                finger.at(MotionEvent.ACTION_DOWN, 5.0)
                finger.refresh()
                finger.at(MotionEvent.ACTION_UP, 5.0)
                repeat(20) { finger.refresh() }
            })
            assertEquals(0, keyboards)

            all("\u001b[?1000l")
            draw()
            finger.at(MotionEvent.ACTION_DOWN, 5.0)
            finger.refresh()
            finger.at(MotionEvent.ACTION_UP, 5.0)
            repeat(20) { finger.refresh() }
            assertEquals(0, keyboards)
            assertEquals(0, links)

            finger.at(MotionEvent.ACTION_DOWN, 5.0)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(700))
            finger.at(MotionEvent.ACTION_UP, 5.0)
            repeat(5) { finger.refresh() }
            assertFalse(view.isSelectingText)

            // Local scrolling still works normally while shifted (and prefetches history rows).
            val topBefore = view.topRow
            finger.swipe(5.0, 5)
            assertTrue("expected scroll while shifted: ${view.topRow} vs $topBefore", view.topRow < topBefore)
            view.mokeScrollToBottom()
            settled()

            // A frame holding history above the screen includes borrowed rows in usedRows() when fitted taller.
            screen.scroll(view.bindingGeneration, 0, 0f)
            until("history margin") { draw(); (screen.drawn?.stamp?.firstRow ?: 0) <= -2 }
            val withHistory = checkNotNull(screen.drawn)
            withHistory.fit(22, null, 0f)
            assertEquals(-2, withHistory.firstRow())
            assertEquals(22, withHistory.usedRows())
            withHistory.show(0, 0f)

            // Clearing visible height restores normal taps immediately.
            view.setMokeVisibleHeightPx(0)
            draw()
            finger.at(MotionEvent.ACTION_DOWN, 5.0)
            finger.refresh()
            finger.at(MotionEvent.ACTION_UP, 5.0)
            until("tap after shift cleared") { finger.refresh(); links > 0 || keyboards > 0 }

            // Sparse primary screen reports only its used rows.
            all("\u001b[2J\u001b[Hprompt$ \r\nsecond")
            settled()
            assertEquals(2, checkNotNull(screen.drawn).usedRows())

            // Real alternate screen (ESC[?1049h]) reports 0 used rows and stays top-aligned and clickable.
            links = 0
            keyboards = 0
            all("\u001b[?1049h\u001b[Hhttps://example.com/alt")
            settled()
            val alt = checkNotNull(screen.drawn)
            assertTrue(alt.alternate())
            assertEquals(0, alt.usedRows())
            view.setMokeVisibleHeightPx(clippedH)
            draw()
            finger.at(MotionEvent.ACTION_DOWN, 1.0)
            finger.refresh()
            finger.at(MotionEvent.ACTION_UP, 1.0)
            until("alternate screen stays clickable while clipped") { finger.refresh(); links > 0 || keyboards > 0 }
        }
    }
}

/** A finger on this handle, [by] pixels below where it came down, and [fingers] in all. */
private fun TextSelectionHandleView.touch(action: Int, by: Float = 0f, fingers: Int = 1) {
    val event = MotionEvent.obtain(0, SystemClock.uptimeMillis(), action, fingers,
        Array(fingers) { MotionEvent.PointerProperties().apply { id = it } },
        Array(fingers) { MotionEvent.PointerCoords().apply { x = it * 5f; y = by } },
        0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
    try { onTouchEvent(event) } finally { event.recycle() }
}

private const val ROWS = 12
/** When a finger last did something in any test here, and later than other tests get. */
private var touched = 60_000L
private val FETCHING = KernelScreen::class.java.getDeclaredField("fetching").apply { isAccessible = true }
private val DIRTY = KernelScreen::class.java.getDeclaredField("dirty").apply { isAccessible = true }
private val MOTION = TerminalView::class.java.getDeclaredField("mMotion").apply { isAccessible = true }
private val STATE = KernelScreen::class.java.getDeclaredField("state").apply { isAccessible = true }
