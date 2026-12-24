package com.briqt.moke.terminal

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.*
import com.briqt.moke.ui.finishTerminalApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** A server may ask something before the terminal is ready. Only then does what is typed go to the kernel. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class)
class TerminalQuestionTest {
    @After fun finishApplication() = finishTerminalApplication()

    private val app get() = ApplicationProvider.getApplicationContext<MokeApplication>()

    private inner class Connecting : KernelTerminal(app) {
        val stages = Channel<Stage>(Channel.UNLIMITED)
        val typed = mutableListOf<String>()
        private val op = OperationId(ULong.MAX_VALUE, ULong.MAX_VALUE)
        private val stopped = CompletableDeferred<Unit>()
        private val served = object : TerminalHandle(NoHandle) {
            override suspend fun next(after: ULong): TerminalProjection {
                val stage = stages.receiveCatching().getOrNull() ?: run {
                    stopped.await()
                    throw KernelException.Closed()
                }
                val update = VtEngineUpdate(screen.id, after.toLong() + 1, 1, 1, 1, 1, 1, false, 1, 0, 0, null,
                    emptyList(), false, false, 0u, 0u, false)
                return TerminalProjection(listOf(VtScrollRoute.LOCAL), false, after + 1u, false, "", update, stage,
                    null, 0, null, null, "", null)
            }
            override suspend fun literal(bytes: ByteArray, enter: Boolean): InputResult {
                typed += bytes.decodeToString()
                return InputResult.ACCEPTED
            }
            override suspend fun stop() { stopped.complete(Unit) }
            override suspend fun changeContext(context: TerminalContext, token: ULong) = Unit
            override suspend fun control(m: VtMutation): VtPoint? = null
            override suspend fun detach(binding: Long) = Unit
        }
        private val kernel = object : Kernel(NoHandle) {
            override suspend fun terminal(op: OperationId): TerminalHandle = served
        }
        override val owner = KernelOwner()
        override fun text() = TerminalText("", "", emptyMap(), "", "", "", "")
        override suspend fun <T> admit(block: suspend (Kernel, OperationId) -> T): T = block(kernel, op)
        override suspend fun open(kernel: Kernel, op: OperationId, seed: KernelSeed) = Admission.ACCEPTED
    }

    private suspend fun until(label: String, condition: () -> Boolean) {
        val limit = System.nanoTime() + 20_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < limit) { label }
            shadowOf(Looper.getMainLooper()).idle()
            yield()
        }
    }

    @Test(timeout = 60_000)
    fun whatIsTypedReachesTheServerWhileItAsks(): Unit = runBlocking {
        val terminal = Connecting()
        val session = HostTerminalSession(terminal, TerminalController(app))
        try {
            session.updateSize(40, 10, 8, 16)
            for (answer in listOf("first\r", "second\r")) {
                terminal.stages.send(Stage.AUTHENTICATING)
                until("not asked") { !session.acceptsInput }
                session.write("too early")
                terminal.stages.send(Stage.ASKING)
                until("asked") { session.acceptsInput }
                session.write(answer)
                until(answer) { answer in terminal.typed }
            }
            assertEquals(listOf("first\r", "second\r"), terminal.typed)
        } finally {
            terminal.stages.close()
            session.dispose()
        }
        until("released") { app.kernelHost.idle }
    }
}
