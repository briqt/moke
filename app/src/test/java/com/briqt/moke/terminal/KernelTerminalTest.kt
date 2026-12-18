package com.briqt.moke.terminal

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.data.Host
import com.briqt.moke.data.summary
import com.briqt.moke.ui.PreviewTestStorage
import com.termux.terminal.TerminalSession
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class])
class KernelTerminalTest {
    private suspend fun until(label: String, condition: () -> Boolean) {
        val limit = System.nanoTime() + 20_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < limit) { label }
            shadowOf(Looper.getMainLooper()).idle()
            yield()
        }
    }

    @Test(timeout = 90_000)
    fun sharedTrustCancellationAndUnboundOutput(): Unit = runBlocking {
        val server = System.getenv("MOKE_SSH_IT")
        assumeNotNull(server)
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val host = Host(host = server!!.substringBeforeLast(':'), port = server.substringAfterLast(':').toInt(),
            username = checkNotNull(System.getenv("MOKE_SSH_IT_USER")), password = checkNotNull(System.getenv("MOKE_SSH_IT_PASS")))
        assertTrue(app.hostStore.save(listOf(host)))
        val old = HostKeyPrompt.autoTrust
        val joined = AtomicBoolean()
        HostKeyPrompt.autoTrust = false
        HostKeyPrompt.onWaitForTest = { if (it) joined.set(true) }
        val sessions = mutableListOf<TerminalSession>()
        var bells = 0
        var ready = 0
        fun open(): TerminalSession {
            val script = """
                stty raw -echo
                head -c 131072 /dev/zero | tr '\000' x
                printf '\r\n\007\033[5n'
                python3 -c 'import sys; assert sys.stdin.buffer.read(4)==b"\x1b[0n"; print("\033]2;ask\007",flush=True); assert sys.stdin.buffer.read(3)==b"go\r"; print("\r\nTAIL\r\n")'
            """.trimIndent()
            val transport = KernelSshTransport(host.summary(),app,startupCommand = script)
            transport.onEstablished = { ready++ }
            val controller = TerminalController(app)
            controller.onAlert = { _,_ -> bells++ }
            return TerminalSession(transport,2000,controller,transport).also {
                sessions.add(it)
                it.updateSize(80,24,8,16)
            }
        }
        try {
            val first = open()
            until("first trust prompt") { HostKeyPrompt.pending.value != null }
            val prompt = checkNotNull(HostKeyPrompt.pending.value)
            val next = open()
            until("second waiter") { joined.get() }
            first.dispose()
            assertEquals(prompt.id, HostKeyPrompt.pending.value?.id)
            HostKeyPrompt.resolve(prompt.id,true)
            until("status reply and title") { next.title == "ask" || !next.isRunning }
            assertTrue(next.isRunning)
            assertEquals(1,ready)
            assertEquals(1,bells)
            val screen = next.emulator as KernelScreen
            screen.viewport(1,0,0f)
            until("initial frame") { screen.frame(1,0,0f,-1,-1,-1,-1,null,null) != null }
            screen.detachView(1)
            next.write("go\r")
            until("remote exit") { !next.isRunning }
            assertEquals(0,next.exitStatus)
            screen.viewport(2,0,0f)
            until("retained tail") {
                screen.frame(2,0,0f,-1,-1,-1,-1,null,null)?.let { screen.displayed(it) }
                screen.visibleText(0).contains("TAIL")
            }
            next.updateSize(82, 25, 8, 16)
            screen.resetPalette()
            until("resize retained screen") {
                screen.frame(2,0,0f,-1,-1,-1,-1,null,null)?.columns() == 82
            }
            assertEquals(1,ready)
            assertEquals(1,bells)
        } finally {
            sessions.forEach { it.dispose() }
            HostKeyPrompt.autoTrust = old
            HostKeyPrompt.onWaitForTest = null
        }
    }
}
