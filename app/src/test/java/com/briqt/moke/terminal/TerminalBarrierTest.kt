package com.briqt.moke.terminal

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.Admission
import com.briqt.moke.core.uniffi.Kernel
import com.briqt.moke.core.uniffi.OperationId
import com.briqt.moke.ui.finishTerminalApplication
import com.termux.terminal.TerminalSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
class TerminalBarrierTest {
    @After fun finishApplication() = finishTerminalApplication()

    private suspend fun until(label: String, condition: () -> Boolean) {
        val limit = System.nanoTime() + 20_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < limit) { label }
            shadowOf(Looper.getMainLooper()).idle()
            yield()
        }
    }

    @Test(timeout = 60_000)
    fun aBarrierWaitsForEarlierCommandsAndFailsWithItsTerminal(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val terminal = PreviewTransport(app)
        val session = TerminalSession(terminal, 200, TerminalController(app), terminal)
        try {
            session.updateSize(40, 10, 8, 16)
            // Resolved only after every command queued before it ran.
            val held = CompletableDeferred<Unit>()
            val ran = CompletableDeferred<Unit>()
            assertTrue(terminal.dispatch { ran.complete(Unit); held.await() })
            val gate = checkNotNull(terminal.barrier())
            until("earlier command running") { ran.isCompleted }
            repeat(50) { yield() }
            assertFalse(gate.isCompleted)
            held.complete(Unit)
            until("barrier reached") { gate.isCompleted }
            assertTrue(gate.await())
            // A barrier the pump never reaches fails with its terminal.
            val stuck = CompletableDeferred<Unit>()
            assertTrue(terminal.dispatch { stuck.await() })
            val late = checkNotNull(terminal.barrier())
            terminal.close()
            until("barrier failed") { late.isCompleted }
            assertFalse(late.await())
            assertNull(terminal.barrier())
        } finally {
            terminal.close()
            until("terminal released") { app.kernelHost.idle }
        }
    }

    @Test(timeout = 60_000)
    fun noBarrierIsQueuedOnceThePumpCannotRunAgain(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val ended = CompletableDeferred<Unit>()
        // Its start ends by itself, before any close: the admission is refused.
        val terminal = object : PreviewTransport(app) {
            override suspend fun open(kernel: Kernel, op: OperationId, seed: KernelSeed) = Admission.BUSY
            override fun failed(session: TerminalSession, failure: Throwable) = Unit
            override fun released() { ended.complete(Unit) }
        }
        val session = TerminalSession(terminal, 200, TerminalController(app), terminal)
        try {
            session.updateSize(40, 10, 8, 16)
            until("start ended") { ended.isCompleted }
            assertNull(terminal.barrier())
        } finally {
            terminal.close()
            until("terminal released") { app.kernelHost.idle }
        }
    }
}
