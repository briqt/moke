package com.briqt.moke.terminal

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.MokeApplication
import com.briqt.moke.data.Host
import com.briqt.moke.data.summary
import com.briqt.moke.ui.PreviewTestStorage
import java.net.ConnectException
import java.net.Socket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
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
    fun kernelBackendServesHttpUntilTheSessionCloses(): Unit = runBlocking {
        val server = System.getenv("MOKE_SSH_IT")
        val tunnel = System.getenv("MOKE_SSH_IT_TUNNEL")
        assumeTrue(server != null && tunnel != null)
        val app = ApplicationProvider.getApplicationContext<MokeApplication>()
        val host = Host(host = server!!.substringBeforeLast(':'), port = server.substringAfterLast(':').toInt(),
            username = checkNotNull(System.getenv("MOKE_SSH_IT_USER")), password = checkNotNull(System.getenv("MOKE_SSH_IT_PASS")))
        assertTrue(app.hostStore.save(listOf(host)))
        val old = HostKeyPrompt.autoTrust
        HostKeyPrompt.autoTrust = true
        val ts = app.sessions.open(host.summary(), ephemeral = true)
        try {
            ts.session.updateSize(80, 24, 8, 16)
            until("ready") { ts.dataReady.value }
            val forwards = PortForwards(KernelForwardBackend(ts.transport as KernelForwardSource))
            val target = PortForwards.Target(tunnel!!.substringAfterLast(':').toInt(),
                tunnel.substringBeforeLast(':').removeSurrounding("[", "]"))
            val port = checkNotNull(forwards.start(target))
            val entry = forwards.entries.value.single()
            assertEquals(PortForwards.Entry(target, port, PortForwards.State.ACTIVE, entry.gen), entry)
            get(port)
            get(port)
            assertEquals(port, forwards.start(target))
            assertEquals(entry, forwards.entries.value.single())
            forwards.stop(target)
            assertTrue(forwards.entries.value.isEmpty())
            refused(port)
            assertEquals(port, forwards.start(target, port))
            app.sessions.close(ts.id)
            until("forwards closed with the session") { forwards.entries.value.isEmpty() }
            until("listener closed with the session") { runCatching { Socket("127.0.0.1", port).close() }.isFailure }
        } finally {
            app.sessions.close(ts.id)
            HostKeyPrompt.autoTrust = old
            until("application work reclaimed") { app.kernelHost.idle }
            app.kernelHost.finishApplication()
        }
    }
}
