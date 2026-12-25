package com.briqt.moke.terminal

import android.app.Activity
import android.os.Looper
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.*
import com.briqt.moke.ui.CompositionOrderTest.Restarts
import com.briqt.moke.ui.finishTerminalApplication
import com.termux.view.TerminalView
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * A server may ask something before the terminal is ready. Only then does what is typed go to the kernel, and it
 * says which question it was typed for.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [Restarts::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TerminalQuestionTest {
    @After fun finishApplication() {
        Restarts.onRestart = null
        finishTerminalApplication()
    }

    private val app get() = ApplicationProvider.getApplicationContext<MokeApplication>()

    private inner class Connecting : KernelTerminal(app) {
        private val stages = Channel<Pair<Stage, ULong>>(Channel.UNLIMITED)
        /** What the kernel got, after the number of the question it was typed for. */
        val typed = CopyOnWriteArrayList<String>()
        private val op = OperationId(ULong.MAX_VALUE, ULong.MAX_VALUE)
        private val stopped = CompletableDeferred<Unit>()
        private val served = object : TerminalHandle(NoHandle) {
            override suspend fun next(after: ULong): TerminalProjection {
                val (stage, question) = stages.receiveCatching().getOrNull() ?: run {
                    stopped.await()
                    throw KernelException.Closed()
                }
                val update = VtEngineUpdate(screen.id, after.toLong() + 1, 1, 1, 1, 1, 1, false, 1, 0, 0, 0, null,
                    emptyList(), false, false, 0u, 0u, false)
                return TerminalProjection(listOf(VtScrollRoute.LOCAL), stage == Stage.READY, after + 1u, false,
                    "$stage $question", update, stage, null, 0, null, null, "", null, question)
            }
            override suspend fun literal(bytes: ByteArray, enter: Boolean, question: ULong): InputResult {
                typed += "$question ${bytes.decodeToString()}"
                return InputResult.ACCEPTED
            }
            override suspend fun send(intent: VtInput, count: UInt, scroll: ULong?, mode: Long,
                attachment: TerminalContext?, question: ULong): InputResult {
                typed += "$question ${(intent as VtInput.Character).scalar.toInt().toChar()}"
                return InputResult.ACCEPTED
            }
            override suspend fun stop() { stopped.complete(Unit) }
            override suspend fun changeContext(context: TerminalContext, token: ULong) = Unit
            override suspend fun control(m: VtMutation) = Unit
            override suspend fun detach(binding: Long) = Unit
            override suspend fun framePart(q: VtFrameRequest): ByteArray = throw VtException.Closed()
        }
        private val kernel = object : Kernel(NoHandle) {
            override suspend fun terminal(op: OperationId): TerminalHandle = served
        }
        override val owner = KernelOwner()
        override fun text() = TerminalText("", "", emptyMap(), "", "", "", "")
        override suspend fun <T> admit(block: suspend (Kernel, OperationId) -> T): T = block(kernel, op)
        override suspend fun open(kernel: Kernel, op: OperationId, seed: KernelSeed) = Admission.ACCEPTED

        /** Returns once the screen shows it. */
        suspend fun enter(stage: Stage, question: ULong = 0u) {
            stages.send(stage to question)
            until("$stage $question") { screen.title == "$stage $question" }
        }
        fun end() { stages.close() }
    }

    private suspend fun until(label: String, condition: () -> Boolean) {
        val limit = System.nanoTime() + 20_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < limit) { label }
            shadowOf(Looper.getMainLooper()).idle()
            yield()
        }
    }

    private fun connecting(test: suspend (Connecting, HostTerminalSession, TerminalController) -> Unit) = runBlocking {
        val terminal = Connecting()
        val controller = TerminalController(app)
        val session = HostTerminalSession(terminal, controller)
        try {
            session.updateSize(40, 10, 8, 16)
            test(terminal, session, controller)
        } finally {
            controller.view = null
            terminal.end()
            session.dispose()
        }
        until("released") { app.kernelHost.idle }
    }

    @Test(timeout = 60_000)
    fun whatIsTypedReachesTheServerWhileItAsks() = connecting { terminal, session, _ ->
        for (question in 1uL..2uL) {
            terminal.enter(Stage.AUTHENTICATING)
            session.write("too early")
            terminal.enter(Stage.ASKING, question)
            session.write("answer")
            until("answered") { terminal.typed.size == question.toInt() }
        }
        assertEquals(listOf("1 answer", "2 answer"), terminal.typed)
    }

    /** The kernel drops what it gets too late, and for that it has to know what the user saw. */
    @Test(timeout = 60_000)
    fun inputThatWaitsKeepsTheQuestionItWasTypedFor() = connecting { terminal, session, _ ->
        terminal.enter(Stage.ASKING, 1u)
        for ((stage, question) in listOf(Stage.ASKING to 2uL, Stage.READY to 0uL)) {
            val gate = CompletableDeferred<Unit>()
            assertTrue(terminal.dispatch { gate.await() })
            session.write("late")
            terminal.enter(stage, question)
            session.write("now")
            assertEquals(emptyList<String>(), terminal.typed)
            gate.complete(Unit)
            until("sent") { terminal.typed.size == 2 }
            assertEquals(listOf("${if (question == 0uL) 2 else 1} late", "$question now"), terminal.typed)
            terminal.typed.clear()
        }
    }

    /** The input method on [session], started over whenever the host asks for that. */
    private inner class Keyboard(session: HostTerminalSession, controller: TerminalController) {
        private val view: TerminalView
        var restarts = 0
        var connection: InputConnection

        init {
            // A key of its own only reaches a view in a window that has the focus.
            val activity = Robolectric.buildActivity(Activity::class.java).setup().windowFocusChanged(true).get()
            view = TerminalView(activity, null)
            controller.view = view
            view.setTerminalViewClient(controller)
            view.setTextSize(16)
            activity.setContentView(view, FrameLayout.LayoutParams(600, 400))
            view.layout(0, 0, 600, 400)
            view.attachSession(session)
            view.isFocusableInTouchMode = true
            view.requestFocus()
            connection = connect()
            Restarts.onRestart = {
                restarts++
                val old = connection
                connection = connect()
                old.closeConnection()
            }
        }

        private fun connect(): InputConnection = checkNotNull(view.onCreateInputConnection(EditorInfo()))
    }

    @Test(timeout = 60_000)
    fun textBeingComposedIsNotForTheNextQuestion() = connecting { terminal, session, controller ->
        val keyboard = Keyboard(session, controller)
        terminal.enter(Stage.ASKING, 1u)
        for ((stage, question) in listOf(Stage.ASKING to 2uL, Stage.READY to 0uL)) {
            keyboard.connection.setComposingText("s", 1)
            terminal.enter(stage, question)
            keyboard.connection.commitText("x", 1)
            until("sent") { terminal.typed.isNotEmpty() }
            assertEquals(listOf("$question x"), terminal.typed)
            terminal.typed.clear()
        }
        assertEquals(2, keyboard.restarts)
    }

    /** An answer that is still open when Enter comes belongs to that Enter, and is over with it. */
    @Test(timeout = 60_000)
    fun enterTakesTheTextBeingComposedAlong() = connecting { terminal, session, controller ->
        val keyboard = Keyboard(session, controller)
        for ((stage, question) in listOf(Stage.ASKING to 1uL, Stage.ASKING to 2uL, Stage.READY to 0uL)) {
            terminal.enter(stage, question)
            keyboard.connection.setComposingText("s", 1)
            keyboard.connection.performEditorAction(EditorInfo.IME_ACTION_UNSPECIFIED)
            until("sent") { terminal.typed.size == 2 }
            assertEquals(listOf("$question s", "$question \n"), terminal.typed)
            terminal.typed.clear()
        }
        assertEquals(3, keyboard.restarts)
    }
}
