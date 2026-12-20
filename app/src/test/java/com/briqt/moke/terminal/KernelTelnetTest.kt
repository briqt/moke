package com.briqt.moke.terminal

import com.briqt.moke.data.StoreResult.Saved
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.data.Host
import com.briqt.moke.data.HostProtocol
import com.briqt.moke.data.TelnetCharset
import com.briqt.moke.data.summary
import com.briqt.moke.ui.PreviewTestStorage
import com.briqt.moke.ui.finishTerminalApplication
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class])
class KernelTelnetTest {
    @After fun finishApplication() = finishTerminalApplication(timeoutMs = 20_000L)

    private suspend fun until(label: String, condition: () -> Boolean) {
        val limit = System.nanoTime() + 20_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < limit) { label }
            shadowOf(Looper.getMainLooper()).idle()
            yield()
        }
    }

    private suspend fun shows(ts: TermSession, part: String) {
        val screen = ts.session.emulator as KernelScreen
        screen.viewport(1, 0, 0f)
        until(part) {
            screen.frame(1, 0, 0f, -1, -1, -1, -1, null, null)?.let { screen.displayed(it) }
            screen.visibleText(0).contains(part)
        }
    }

    private fun address(variable: String): Pair<String, Int> {
        val value = checkNotNull(System.getenv(variable)) { variable }
        return value.substringBeforeLast(':') to value.substringAfterLast(':').toInt()
    }

    @Test(timeout = 90_000)
    fun directAndJumpTelnetUseTheKernelLink(): Unit = runBlocking {
        assumeNotNull(System.getenv("MOKE_TELNET_IT"))
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val (jumpHost, jumpPort) = address("MOKE_SSH_IT_JUMP")
        val jump = Host(host = jumpHost, port = jumpPort, username = checkNotNull(System.getenv("MOKE_SSH_IT_USER")),
            password = checkNotNull(System.getenv("MOKE_SSH_IT_PASS")))
        val (behindHost, behindPort) = address("MOKE_TELNET_IT_BEHIND")
        val behind = Host(hostProtocol = HostProtocol.TELNET, host = behindHost, port = behindPort, jumpHostId = jump.id)
        val (directHost, directPort) = address("MOKE_TELNET_IT")
        val direct = Host(hostProtocol = HostProtocol.TELNET, host = directHost, port = directPort)
        for (entry in listOf(jump, behind, direct)) assertTrue(app.kernelStores.putHost(entry, false) is Saved)
        val sessions = mutableListOf<TermSession>()
        val size = "printf 'S%sZ\\n' \"\$(stty size)\"\r"
        try {
            val viaJump = app.sessions.open(behind.summary(), jumpHost = jump.summary(), networkEpoch = 0, ephemeral = true)
            sessions.add(viaJump)
            assertTrue(viaJump.transport is KernelTelnetTransport)
            viaJump.session.updateSize(80, 24, 8, 16)
            // Only the jump host has an identity on this route.
            until("jump host key") { HostKeyPrompt.pending.value != null }
            val prompt = checkNotNull(HostKeyPrompt.pending.value)
            assertEquals("${jump.host}:${jump.port}", prompt.target)
            HostKeyPrompt.resolve(prompt.id, true)
            until("ready through the jump host") { viaJump.dataReady.value }
            // The greeting follows the server's negotiation, so the first size is already on its way.
            shows(viaJump, "欢迎")
            viaJump.session.write(size)
            shows(viaJump, "S24 80Z")
            viaJump.session.updateSize(100, 30, 8, 16)
            viaJump.session.write(size)
            shows(viaJump, "S30 100Z")
            assertNull(HostKeyPrompt.pending.value)
            assertNotNull(app.knownHosts.stored(KnownHosts.idOf(jump.host, jump.port)))
            assertNull(app.knownHosts.stored(KnownHosts.idOf(behind.host, behind.port)))
            viaJump.session.write("exit\r")
            until("remote exit") { !viaJump.alive.value }
            shows(viaJump, TerminalStatusText.sessionEnded(app, 0))

            // A character set chosen before the first byte decodes the greeting.
            val plain = app.sessions.open(direct.summary(), networkEpoch = 0, ephemeral = true)
            sessions.add(plain)
            plain.setTelnetCharset(TelnetCharset.GB18030)
            plain.session.updateSize(80, 24, 8, 16)
            until("ready directly") { plain.dataReady.value }
            shows(plain, "欢迎")
            plain.session.write("printf 'X%sX\\n' 汇聚上联\r")
            shows(plain, "X汇聚上联X")
        } finally {
            sessions.forEach { app.sessions.close(it.id) }
        }
    }
}
