package com.briqt.moke.terminal

import com.briqt.moke.data.StoreResult.Saved
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.data.Host
import com.briqt.moke.data.summary
import com.briqt.moke.ui.PreviewTestStorage
import com.briqt.moke.ui.finishTerminalApplication
import java.net.ConnectException
import java.net.Socket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MokeApplication::class, shadows = [PreviewTestStorage::class])
class KernelForwardTest {
    @After fun finishApplication() = finishTerminalApplication(timeoutMs = 20_000L)

    private suspend fun until(label: String, condition: () -> Boolean) {
        val limit = System.nanoTime() + 20_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < limit) { label }
            shadowOf(Looper.getMainLooper()).idle()
            yield()
        }
    }

    /** A request whose upload half closes first, answered in full up to a clean end. */
    private suspend fun get(port: Int) = withContext(Dispatchers.IO) {
        Socket("127.0.0.1", port).use {
            it.soTimeout = 5000
            it.getOutputStream().write("GET / HTTP/1.0\r\n\r\n".toByteArray())
            it.shutdownOutput()
            assertTrue(it.getInputStream().readBytes().decodeToString().startsWith("HTTP/1.0 200"))
        }
    }

    private suspend fun refused(port: Int) = withContext(Dispatchers.IO) {
        assertThrows(ConnectException::class.java) { Socket("127.0.0.1", port).close() }
    }

    @Test(timeout = 90_000)
    fun sessionForwardsAreServedByTheKernel(): Unit = runBlocking {
        val server = System.getenv("MOKE_SSH_IT")
        val tunnel = System.getenv("MOKE_SSH_IT_TUNNEL")
        assumeTrue(server != null && tunnel != null)
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val remote = tunnel!!.substringAfterLast(':').toInt()
        val host = Host(host = server!!.substringBeforeLast(':'), port = server.substringAfterLast(':').toInt(),
            username = checkNotNull(System.getenv("MOKE_SSH_IT_USER")), password = checkNotNull(System.getenv("MOKE_SSH_IT_PASS")),
            forwardPorts = "$remote")
        assertTrue(app.kernelStores.putHost(host, false) is Saved)
        withTrustedHostKey(KnownHosts.idOf(host.host, host.port)) {
            val ts = app.sessions.open(host.summary(), networkEpoch = 0, ephemeral = true)
            try {
                ts.session.updateSize(80, 24, 8, 16)
                val forwards = checkNotNull(ts.forwards)
                // The automatic forward comes with the session.
                until("automatic forward") { forwards.entries.value.singleOrNull()?.state == PortForwards.State.ACTIVE }
                val automatic = forwards.entries.value.single()
                assertEquals(PortForwards.Target(remote), automatic.target)
                get(automatic.localPort)
                // A forward to an explicit address is its own listener.
                val manual = PortForwards.Target(remote, "127.0.0.1")
                val port = checkNotNull(forwards.start(manual))
                assertNotEquals(automatic.localPort, port)
                assertEquals(listOf(automatic.target, manual), forwards.entries.value.map { it.target })
                get(port)
                // Stopping one leaves the other serving.
                forwards.stop(manual)
                refused(port)
                assertEquals(listOf(automatic), forwards.entries.value)
                get(automatic.localPort)
                app.sessions.close(ts.id)
                until("forwards closed with the session") { forwards.entries.value.isEmpty() }
                until("listener closed with the session") {
                    runCatching { Socket("127.0.0.1", automatic.localPort).close() }.isFailure
                }
            } finally {
                app.sessions.close(ts.id)
            }
        }
    }
}
