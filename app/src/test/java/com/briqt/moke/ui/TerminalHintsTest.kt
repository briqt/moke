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
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.*
import com.briqt.moke.data.ScrollMode
import com.briqt.moke.terminal.HostTerminalSession
import com.briqt.moke.terminal.KernelScreen
import com.briqt.moke.terminal.RecordingTerminal
import com.briqt.moke.terminal.TerminalController
import com.briqt.moke.ui.theme.MokeTheme
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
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
    private val waiting = MoshHealth(MoshStatus.NO_CONTACT, 12u, 0u, 0u, null)
    private val handle = object : TerminalHandle(NoHandle) {
        override suspend fun framePart(q: VtFrameRequest): ByteArray = throw VtException.Closed()
    }

    private fun frame(screen: KernelScreen): TerminalProjection {
        val update = VtEngineUpdate(screen.id, 1, 1, 1, 1, 1, 1, false, 1, 0, 0, 0, null,
            listOf(VtEngineEvent(1, VtEngineEffect.Bell)), false, false, 0u, 0u, false)
        return TerminalProjection(listOf(VtScrollRoute.ARROWS), true, 1u, false, "", update,
            Stage.READY, null, 0, null, null, "", waiting.copy(status = MoshStatus.ONLINE, ageSeconds = 0u))
    }

    @Test fun contactAfterBellDoesNotAdvanceActivityOrRequestAnotherFrame() {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<Application>()
        val transport = RecordingTerminal(app)
        val controller = TerminalController(app)
        val session = HostTerminalSession(transport, controller)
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

    @Test fun aProgramStateReachesTheHostAloneAndEndsWithTheTerminal() {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<Application>()
        val transport = RecordingTerminal(app)
        val session = HostTerminalSession(transport, TerminalController(app))
        val blocked = ProgramStatus(ProgramState.BLOCKED, ProgramNeed.PERMISSION, "tool", "", "approve", 5uL)
        try {
            session.updateSize(40, 10, 8, 16)
            val screen = session.emulator as KernelScreen
            val first = frame(screen)
            screen.project(handle, first) {}
            assertNull(transport.program.value)
            // Nothing else is new, as when a state has only stayed long enough.
            val quiet = first.update.copy(events = emptyList())
            screen.project(handle, first.copy(through = 2u, update = quiet, program = blocked, percent = 40u)) {}
            assertEquals(blocked to 40u.toUByte(), transport.program.value to transport.percent.value)
        } finally {
            session.dispose()
        }
        assertNull(transport.program.value)
        assertNull(transport.percent.value)
    }

    @Test fun aSendFailureJoinsTheWaitInOneHint() {
        val offline = waiting.copy(sendFailure = MoshSendFailure.NO_NETWORK)
        for ((health, hint) in listOf(
            offline.copy(status = MoshStatus.ONLINE, ageSeconds = 0u) to "Network unavailable. Will resume automatically.",
            offline.copy(sendFailure = MoshSendFailure.HOST_UNREACHABLE) to
                "Host unreachable · Waiting for server response · 12 s",
            offline.copy(status = MoshStatus.CLOSING) to null,
        )) {
            withHints(health = health) { _, root, _ -> assertEquals(listOfNotNull(hint), root.texts()) }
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

    @Config(qualifiers = "en-w540dp-h640dp-mdpi")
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
        // No room, room for a wrapped line, then room for the full line.
        for ((width, height) in listOf(320 to 64, 360 to 84, 440 to 64)) {
            withHints(ScrollMode.WHEEL, jump = true, viewport = DpSize(width.dp, height.dp)) { view, root, _ ->
                assertEquals(height, view.height)
                assertEquals(width, view.width)
                val button = checkNotNull(root.text(view.context.getString(R.string.scroll_jump_bottom)))
                val message = root.text(view.context.getString(R.string.mosh_waiting_server, 12))
                assertFalse(button.boundsInRoot.isEmpty)
                assertNull(root.text(view.context.getString(R.string.scroll_temporary_wheel)))
                if (width == 320) {
                    assertNull("no room beside the button", message)
                } else {
                    val hint = checkNotNull(message).boundsInRoot
                    assertFalse(hint.isEmpty)
                    assertTrue(hint.bottom <= height && hint.left >= 0)
                    assertTrue("side by side: $hint vs ${button.boundsInRoot}", hint.right < button.boundsInRoot.left)
                }
            }
        }
    }

    private fun RootForTest.texts(): List<String> {
        fun all(node: SemanticsNode): List<String> =
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + node.children.flatMap(::all)
        return all(semanticsOwner.unmergedRootSemanticsNode)
    }

    private fun RootForTest.text(value: String): SemanticsNode? {
        fun find(node: SemanticsNode): SemanticsNode? {
            if (!node.layoutInfo.isPlaced) return null
            if (node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == value } == true) return node
            return node.children.firstNotNullOfOrNull(::find)
        }
        return find(semanticsOwner.unmergedRootSemanticsNode)
    }

    private fun withHints(
        mode: ScrollMode = ScrollMode.SMART,
        jump: Boolean = false,
        health: MoshHealth? = waiting,
        viewport: DpSize? = null,
        test: (TerminalView, RootForTest, RecordingTerminal) -> Unit,
    ) {
        val window = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = window.get()
        val controller = TerminalController(activity)
        val transport = RecordingTerminal(activity)
        val session = HostTerminalSession(transport, controller)
        val view = TerminalView(activity, null).apply {
            setTextSize(16)
            setTerminalViewClient(controller)
            isFocusableInTouchMode = true
        }
        controller.view = view
        val compose = ComposeView(activity)
        val visible = mutableStateOf(jump)
        val clock = BroadcastFrameClock()
        val scope = CoroutineScope(Dispatchers.Main.immediate + clock)
        val recomposer = Recomposer(scope.coroutineContext)
        var nanos = 0L
        fun frames(count: Int) {
            repeat(count) {
                Snapshot.sendApplyNotifications()
                nanos += 16_000_000
                clock.sendFrame(nanos)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
                (compose.getChildAt(0) as RootForTest).measureAndLayoutForTest()
            }
        }
        try {
            scope.launch { recomposer.runRecomposeAndApplyChanges() }
            compose.setParentCompositionContext(recomposer)
            compose.setContent {
                MokeTheme(darkTheme = true) {
                    Box(Modifier.fillMaxSize()) {
                        Box(if (viewport == null) Modifier.fillMaxSize() else Modifier.size(viewport)) {
                            TerminalCanvas(view, controller, Modifier.fillMaxSize())
                            TerminalHints(health, mode, visible.value, {}, {})
                        }
                    }
                }
            }
            activity.setContentView(compose)
            window.windowFocusChanged(true)
            frames(4)
            view.attachSession(session)
            val screen = session.emulator as KernelScreen
            screen.project(handle, frame(screen)) {}
            frames(4)
            val root = compose.getChildAt(0) as RootForTest
            test(view, root, transport)
            if (viewport != null) {
                visible.value = false
                frames(4) // Inside the 120 ms fade.
                test(view, root, transport)
                frames(10)
                assertNull(root.text(activity.getString(R.string.scroll_jump_bottom)))
                val restored = checkNotNull(root.text(activity.getString(R.string.mosh_waiting_server, 12)))
                assertEquals(view.width / 2f, restored.boundsInRoot.center.x, 1f)
            }
        } finally {
            recomposer.cancel()
            scope.cancel()
            session.dispose()
            controller.view = null
            window.pause().stop().destroy()
        }
    }
}
