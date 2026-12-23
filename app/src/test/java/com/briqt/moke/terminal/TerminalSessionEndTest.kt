package com.briqt.moke.terminal

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.*
import com.briqt.moke.ui.finishTerminalApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

/** How a session ends: at most once whatever comes first, and in silence after its disposal. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class)
class TerminalSessionEndTest {
    @After fun finishApplication() = finishTerminalApplication()

    private val app get() = ApplicationProvider.getApplicationContext<MokeApplication>()

    private enum class Step { FRAME_FAULT, END, DISPOSE }

    /** What the terminal reports in [Step.END], with the code the session ends with and whether it is a failure. */
    private enum class Ending(val code: Int, val fails: Boolean) {
        EXITED(0, false), DISCONNECTED(-1, false), ENGINE_FAULT(-1, true),
        /** No last projection: the kernel stopped the session itself, or its screen is gone though nobody stopped it. */
        WITHDRAWN(1, false), SCREEN_GONE(-1, true),
        /** Starting failed before the terminal was admitted; a terminal may report that as a plain end. */
        NOT_STARTED(-1, true), NOT_STARTED_QUIETLY(-1, false);
        val starting get() = this == NOT_STARTED || this == NOT_STARTED_QUIETLY
        val projected get() = !starting && this != WITHDRAWN && this != SCREEN_GONE
    }

    private fun session(terminal: KernelTerminal, controller: TerminalController) =
        HostTerminalSession(terminal, controller)

    /** A terminal whose admission, final projection and frame reads wait for the test. It never uses the kernel. */
    private inner class Scripted(private val ending: Ending, private val events: MutableList<String>) : KernelTerminal(app) {
        val admission = CompletableDeferred<Unit>()
        val first = CompletableDeferred<TerminalProjection>()
        val last = CompletableDeferred<TerminalProjection>()
        val frames = CompletableDeferred<Unit>()
        val read = CompletableDeferred<Unit>()
        private val stopped = CompletableDeferred<Unit>()
        /** Once when the terminal closes and once when its start is over. */
        @Volatile var releases = 0
            private set
        @Volatile var reads = 0
            private set

        val op = OperationId(ULong.MAX_VALUE, ULong.MAX_VALUE)
        val served = object : TerminalHandle(NoHandle) {
            private var asked = 0
            /** The final projection still arrives when it was already on its way as the terminal closed. */
            override suspend fun next(after: ULong): TerminalProjection = when (asked++) {
                0 -> first.await()
                1 -> last.await().also {
                    if (ending == Ending.WITHDRAWN) throw KernelException.Stopped()
                    if (ending == Ending.SCREEN_GONE) throw KernelException.Closed()
                }
                else -> { stopped.await(); throw KernelException.Closed() }
            }
            override suspend fun framePart(q: VtFrameRequest): ByteArray {
                reads++
                // A native read reports its failure even if nobody waits for it any more.
                withContext(NonCancellable) { frames.await() }
                read.complete(Unit)
                error("Broken frame")
            }
            override suspend fun stop() { stopped.complete(Unit) }
            override suspend fun failure() = Unit
            override suspend fun changeContext(context: TerminalContext, token: ULong) = Unit
            override suspend fun control(m: VtMutation): VtPoint? = null
            override suspend fun detach(binding: Long) = Unit
        }
        private val kernel = object : Kernel(NoHandle) {
            override suspend fun terminal(op: OperationId): TerminalHandle = served
        }

        override val owner = KernelOwner()
        override fun text() = TerminalText("", "", emptyMap(), "", "", "", "")
        override suspend fun <T> admit(block: suspend (Kernel, OperationId) -> T): T =
            block(kernel, op)
        override suspend fun open(kernel: Kernel, op: OperationId, seed: KernelSeed): Admission {
            if (!ending.starting) return Admission.ACCEPTED
            admission.await()
            return Admission.BUSY
        }
        override fun ended(snapshot: TerminalProjection, failure: Throwable?) { events += "outcome known" }
        override fun failed(session: HostTerminalSession, failure: Throwable) =
            if (ending == Ending.NOT_STARTED_QUIETLY) session.onProjectedEnd(ending.code) else super.failed(session, failure)
        @Synchronized override fun released() { releases++ }

        fun projection(id: String, through: ULong, ends: Boolean): TerminalProjection {
            val bell = if (ends) listOf(VtEngineEvent(1, VtEngineEffect.Bell)) else emptyList()
            val fault = ends && ending == Ending.ENGINE_FAULT
            val update = VtEngineUpdate(id, through.toLong(), 1, 1, 1, 1, 1, false, 1, 0, 0, null, bell, false,
                ends && !fault, 0u, 0u, false)
            return TerminalProjection(listOf(VtScrollRoute.LOCAL), true, through, false, if (ends) "last" else "first",
                update, if (fault) Stage.ENGINE_FAULT else if (ends) Stage.ENDED else Stage.READY, null,
                if (ends) ending.code else 0, null, null, "", null)
        }
    }

    private suspend fun until(label: String, condition: () -> Boolean) {
        val limit = System.nanoTime() + 20_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < limit) { label }
            shadowOf(Looper.getMainLooper()).idle()
            yield()
        }
    }

    @Test(timeout = 120_000)
    fun aFrameFaultTheTerminalsEndAndADisposalEndTheSessionOnceInAnyOrder(): Unit = runBlocking {
        fun <T> orders(items: List<T>): List<List<T>> =
            if (items.isEmpty()) listOf(emptyList()) else items.flatMap { head -> orders(items - head).map { listOf(head) + it } }
        for (ending in Ending.entries) for (order in orders(Step.entries)) endOnce(ending, order)
    }

    private suspend fun endOnce(ending: Ending, order: List<Step>) {
        val case = "$ending $order"
        val events = mutableListOf<String>()
        val controller = TerminalController(app, onFinished = { events += "finished $it" }, onTitle = { events += "title $it" })
        controller.onAlert = { _, _ -> events += "bell" }
        controller.onActivity = { events += "activity" }
        val terminal = Scripted(ending, events)
        val session = session(terminal, controller)
        ShadowToast.reset()
        try {
            session.updateSize(40, 10, 8, 16)
            val screen = session.emulator as KernelScreen
            val ready = terminal.projection(screen.id, 1u, ends = false)
            // A start that fails later never delivers a projection; the frame read needs one all the same.
            if (ending.starting) screen.project(terminal.served, ready) else terminal.first.complete(ready)
            until("$case: first projection") { "title first" in events }
            screen.viewport(1, 0, 0f)
            until("$case: frame requested") { terminal.reads == 1 }
            val fetching = KernelScreen::class.java.getDeclaredField("fetching").apply { isAccessible = true }
            events.clear()

            var closed = false
            var silent: List<String>? = null
            for (step in order) {
                when (step) {
                    Step.FRAME_FAULT -> {
                        terminal.frames.complete(Unit)
                        // Another read starts only once the screen dealt with the failed one.
                        if (silent == null) screen.project(terminal.served, ready)
                        // After a disposal no read follows, so wait for the fetch that owns this one to leave.
                        until("$case: frame fault") {
                            if (silent == null) terminal.reads > 1
                            else terminal.read.isCompleted && !fetching.getBoolean(screen)
                        }
                        closed = true
                    }
                    Step.END -> {
                        if (ending.starting) terminal.admission.complete(Unit)
                        else terminal.last.complete(terminal.projection(screen.id, 2u, ends = true))
                        until("$case: end") { if (closed) terminal.releases == 2 else events.any { it.startsWith("finished") } }
                        // Whoever waits for the terminal to be admitted learns that it never will be, also while it is still open.
                        coroutineScope {
                            val admitted = async { terminal.admitted() }
                            until("$case: admission") { admitted.isCompleted }
                            assertEquals(case, terminal.op.takeUnless { ending.starting }, admitted.await())
                        }
                        closed = closed || ending.fails
                    }
                    Step.DISPOSE -> {
                        session.dispose()
                        assertNull(case, session.emulator)
                        silent = events.toList()
                        closed = true
                    }
                }
            }
            session.dispose()
            until("$case: terminal released") { terminal.releases == 2 && app.kernelHost.idle }

            val heard = order.takeWhile { it != Step.DISPOSE }
            val code = when (heard.firstOrNull()) {
                null -> null
                Step.END -> ending.code
                else -> -1
            }
            val outcome = "outcome known".takeIf { heard.firstOrNull() == Step.END && ending.projected }
            assertEquals(case, listOfNotNull(outcome, code?.let { "finished $it" }),
                events.filter { it.startsWith("outcome") || it.startsWith("finished") })
            val failed = Step.FRAME_FAULT in heard || (Step.END in heard && ending.fails)
            assertEquals(case, failed, controller.engineFailed.value)
            assertEquals(case, if (failed) 1 else 0, ShadowToast.shownToastCount())
            assertEquals("$case: heard after disposal", silent, events)
        } finally {
            terminal.admission.complete(Unit)
            terminal.first.complete(terminal.projection("", 1u, ends = false))
            terminal.last.complete(terminal.projection("", 2u, ends = true))
            terminal.frames.complete(Unit)
            session.dispose()
        }
    }

    @Test fun aStartThatThrowsEndsTheSessionOnceAndTakesNoInput() {
        val codes = mutableListOf<Int>()
        val controller = TerminalController(app, onFinished = { codes += it })
        var closes = 0
        val terminal = object : RecordingTerminal(app) {
            override fun start(session: HostTerminalSession): Unit = error("Refused")
            override fun released() { closes++ }
        }
        val session = session(terminal, controller)
        ShadowToast.reset()
        try {
            session.updateSize(80, 24, 8, 16)
            session.writeCharacter('a'.code, false, false, false)
            session.write("b")
            session.updateSize(90, 24, 8, 16)
            assertFalse(session.isRunning)
            assertEquals(-1, session.exitStatus)
            assertEquals(listOf(-1), codes)
            assertTrue(controller.engineFailed.value)
            assertEquals(1, ShadowToast.shownToastCount())
            assertEquals("", terminal.typed)
        } finally {
            session.dispose()
        }
        assertEquals(1, closes)
        assertEquals(listOf(-1), codes)
    }
}
