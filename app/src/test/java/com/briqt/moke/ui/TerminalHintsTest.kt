package com.briqt.moke.ui

import android.app.Application
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.*
import com.briqt.moke.data.ScrollMode
import com.briqt.moke.terminal.KernelScreen
import com.briqt.moke.terminal.RecordingTerminal
import com.briqt.moke.terminal.TerminalController
import com.briqt.moke.ui.theme.MokeTheme
import com.termux.terminal.TerminalSession
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import java.time.Duration
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, qualifiers = "en-w320dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TerminalHintsTest {
    private val waiting = MoshHealth(MoshStatus.NO_CONTACT, 12u, 0u, 0u)
    private val handle = object : TerminalHandle(NoHandle) {
        override suspend fun framePart(q: VtFrameRequest): ByteArray = throw VtException.Closed()
    }

    private fun frame(screen: KernelScreen): TerminalProjection {
        val update = VtEngineUpdate(screen.id, 1, 1, 1, 1, 1, 1, false, 1, 0, 0, null,
            listOf(VtEngineEvent(1, VtEngineEffect.Bell)), false, false, 0u, 0u, false)
        return TerminalProjection(listOf(VtScrollRoute.ARROWS), true, 1u, false, "", update,
            Stage.READY, null, 0, null, null, "", waiting.copy(status = MoshStatus.ONLINE, ageSeconds = 0u))
    }

    @Test fun contactAfterBellDoesNotAdvanceActivityOrRequestAnotherFrame() {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<Application>()
        val transport = RecordingTerminal(app)
        val controller = TerminalController(app)
        val session = TerminalSession(transport, 2000, controller, transport)
        try {
            session.updateSize(40, 10, 8, 16)
            val screen = session.emulator as KernelScreen
            var bells = 0
            var requests = 0
            var now = 100L
            var lastActivity = 0L
            controller.onActivity = { lastActivity = now }
            controller.onAlert = { _, _ -> bells++ }
            val first = frame(screen)
            screen.project(handle, first) { requests++ }
            assertEquals(1, bells)
            assertEquals(100L, lastActivity)
            assertEquals(1, requests)
            now = 9000L
            val next = first.copy(through = 2u, update = first.update.copy(events = emptyList()), mosh = waiting)
            screen.project(handle, next) { requests++ }
            assertEquals(waiting, transport.moshHealth.value)
            assertEquals(1, bells)
            assertEquals(100L to 1, lastActivity to requests)
            val another = first.update.copy(events = listOf(VtEngineEvent(3, VtEngineEffect.Bell)))
            screen.project(handle, next.copy(through = 3u, update = another)) { requests++ }
            assertEquals(2, bells)
            assertEquals(now to 2, lastActivity to requests)
        } finally {
            session.dispose()
        }
    }

    @Test fun touchesStartingOnTheHintReachTheTerminal() = withHints { view, root, transport ->
        var taps = 0
        var holds = 0
        val controller = TerminalController(view.context)
        view.setTerminalViewClient(object : TerminalViewClient by controller {
            override fun onSingleTapUp(e: MotionEvent?) { taps++ }
            override fun onLongPress(event: MotionEvent?): Boolean { holds++; return true }
        })
        val message = checkNotNull(root.text(view.context.getString(R.string.mosh_waiting_server, 12)))
        val center = message.boundsInRoot.center
        val main = shadowOf(Looper.getMainLooper())
        fun gesture(hold: Boolean = false, drag: Boolean = false) {
            val down = SystemClock.uptimeMillis()
            fun send(action: Int, offset: Float = 0f) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, center.x, center.y + offset, 0)
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                (root as View).dispatchTouchEvent(event)
                event.recycle()
                main.idleFor(Duration.ofMillis(20))
            }
            send(MotionEvent.ACTION_DOWN)
            if (hold) main.idleFor(Duration.ofMillis(ViewConfiguration.getLongPressTimeout() + 50L))
            if (drag) send(MotionEvent.ACTION_MOVE, 100f)
            send(MotionEvent.ACTION_UP, if (drag) 100f else 0f)
            main.idleFor(Duration.ofMillis(ViewConfiguration.getDoubleTapTimeout() + 50L))
        }
        gesture()
        assertEquals(1, taps)
        gesture(hold = true)
        assertEquals(1, holds)
        assertTrue(transport.sent.isEmpty())
        gesture(drag = true)
        assertTrue(transport.sent.any { it is VtInput.Physical && it.key == "DPAD_UP" })
    }

    @Test fun jumpAndContactTakePriorityOverManualSwipe() {
        withHints(ScrollMode.WHEEL, jump = false) { view, root, _ ->
            val swipe = checkNotNull(root.text(view.context.getString(R.string.scroll_temporary_wheel)))
            val message = checkNotNull(root.text(view.context.getString(R.string.mosh_waiting_server, 12)))
            assertTrue(message.boundsInRoot.top > swipe.boundsInRoot.bottom)
        }
        withHints(ScrollMode.WHEEL, jump = true) { view, root, _ ->
            val button = checkNotNull(root.text(view.context.getString(R.string.scroll_jump_bottom)))
            val message = checkNotNull(root.text(view.context.getString(R.string.mosh_waiting_server, 12)))
            assertNull(root.text(view.context.getString(R.string.scroll_temporary_wheel)))
            assertTrue(message.boundsInRoot.bottom < button.boundsInRoot.top)
        }
        withHints(ScrollMode.WHEEL, jump = true, health = null) { view, root, _ ->
            assertNotNull(root.text(view.context.getString(R.string.scroll_temporary_wheel)))
        }
    }

    private fun RootForTest.text(value: String): SemanticsNode? {
        fun find(node: SemanticsNode): SemanticsNode? {
            if (node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == value } == true) return node
            return node.children.firstNotNullOfOrNull(::find)
        }
        return find(semanticsOwner.unmergedRootSemanticsNode)
    }

    private fun withHints(
        mode: ScrollMode = ScrollMode.SMART,
        jump: Boolean = false,
        health: MoshHealth? = waiting,
        test: (TerminalView, RootForTest, RecordingTerminal) -> Unit,
    ) {
        val window = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = window.get()
        val controller = TerminalController(activity)
        val transport = RecordingTerminal(activity)
        val session = TerminalSession(transport, 2000, controller, transport)
        val view = TerminalView(activity, null).apply {
            setTextSize(16)
            setTerminalViewClient(controller)
            isFocusableInTouchMode = true
        }
        controller.view = view
        val compose = ComposeView(activity)
        try {
            compose.setContent {
                MokeTheme(darkTheme = true) {
                    Box(Modifier.fillMaxSize()) {
                        TerminalCanvas(view, controller, Modifier.fillMaxSize())
                        TerminalHints(health, mode, jump, {}, {})
                    }
                }
            }
            activity.setContentView(compose)
            window.windowFocusChanged(true)
            fun settle() {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250))
            }
            settle()
            view.attachSession(session)
            val screen = session.emulator as KernelScreen
            screen.project(handle, frame(screen)) {}
            settle()
            test(view, compose.getChildAt(0) as RootForTest, transport)
        } finally {
            session.dispose()
            controller.view = null
            window.pause().stop().destroy()
        }
    }
}
