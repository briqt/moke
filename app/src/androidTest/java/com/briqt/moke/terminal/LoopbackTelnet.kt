package com.briqt.moke.terminal

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.briqt.moke.MokeApplication
import com.briqt.moke.data.Host
import com.briqt.moke.data.HostProtocol
import com.briqt.moke.data.summary
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking

/**
 * A Telnet peer on the loopback interface, reached by a saved host through the application's session manager and
 * the kernel's Telnet link. Output goes to the terminal as written; input is read back as it arrives on the wire,
 * with negotiation removed. Input is delimited by a marker sent through the same input queue, never by timing.
 */
internal class LoopbackTelnet private constructor(private val app: MokeApplication) : AutoCloseable {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
    private val peer = CompletableFuture<Socket>()
    private val received = ByteArrayOutputStream()
    private val lock = Object()
    private val markers = AtomicInteger()
    private val host = Host(id = "loopback-telnet", label = "loopback", hostProtocol = HostProtocol.TELNET,
        host = "127.0.0.1", port = server.localPort)
    lateinit var ts: TermSession
        private set

    private val reader = thread(name = "loopback-telnet", isDaemon = true) {
        val socket = try { server.accept() } catch (_: Exception) { return@thread }
        peer.complete(socket)
        val input = socket.getInputStream()
        // Data bytes only: commands, options and subnegotiations are dropped, a doubled IAC is one data byte.
        var state = 0
        while (true) {
            val b = try { input.read() } catch (_: Exception) { -1 }
            if (b < 0) break
            state = when (state) {
                0 -> if (b == IAC) 1 else { data(b); 0 }
                1 -> when (b) { IAC -> { data(b); 0 }; SB -> 3; in WILL..DONT -> 2; else -> 0 }
                2 -> 0
                3 -> if (b == IAC) 4 else 3
                else -> if (b == SE) 0 else 3
            }
        }
    }

    private fun data(b: Int) = synchronized(lock) {
        received.write(b)
        lock.notifyAll()
    }

    /** Opens the session, measures it at [columns] by [rows] and waits until it is ready for input. */
    private fun start(columns: Int, rows: Int) {
        check(runBlocking { app.hostStore.updateAll { current -> current.filter { it.id != host.id } + host } })
        ts = onMain {
            app.sessions.open(host.summary(), ephemeral = true, suppressLogin = true).also {
                it.session.updateSize(columns, rows, 8, 16)
            }
        }
        peer.get(20, TimeUnit.SECONDS)
        await("session ready") { onMain { ts.dataReady.value } }
    }

    /** Sends [text] as remote output and waits until the terminal has applied all of it. */
    fun output(text: String) {
        val sync = "sync-${markers.incrementAndGet()}"
        send(text + "\u001b]2;$sync\u0007")
        await("output applied") { onMain { ts.session.title == sync } }
    }

    /** Sends [text] as remote output without waiting for the terminal. */
    fun send(text: String) {
        peer.get(1, TimeUnit.SECONDS).getOutputStream().apply {
            write(text.toByteArray(Charsets.UTF_8))
            flush()
        }
    }

    /**
     * The input that arrived since the last call, as it arrived on the wire. A marker submitted through the same
     * input queue delimits it, so input still queued is counted and nothing sent later is.
     */
    fun take(): String {
        val marker = "MARK${markers.incrementAndGet()}"
        (ts.transport as KernelTerminal).submit(marker, false)
        val deadline = SystemClock.uptimeMillis() + 20_000
        synchronized(lock) {
            while (true) {
                val text = received.toByteArray().toString(Charsets.UTF_8)
                val at = text.indexOf(marker)
                if (at >= 0) {
                    received.reset()
                    received.write(text.substring(at + marker.length).toByteArray(Charsets.UTF_8))
                    return text.substring(0, at)
                }
                val left = deadline - SystemClock.uptimeMillis()
                check(left > 0) { "marker $marker not received after ${text.length} characters" }
                lock.wait(left)
            }
        }
    }

    /** Runs [action] and returns only the input it caused. */
    fun input(action: () -> Unit = {}): String {
        take()
        action()
        return take()
    }

    override fun close() {
        if (::ts.isInitialized) {
            onMain { app.sessions.close(ts.id) }
            await("session reclaimed") { app.kernelHost.idle }
        }
        runCatching { peer.getNow(null)?.close() }
        server.close()
        reader.join(5_000)
        runBlocking { app.hostStore.remove(host.id) }
    }

    fun <T> onMain(block: () -> T): T {
        val task = FutureTask(Callable { block() })
        instrumentation.runOnMainSync(task)
        return try {
            task.get(10, TimeUnit.SECONDS)
        } catch (error: ExecutionException) {
            throw (error.cause ?: error)
        }
    }

    /** Checks again each time the main thread has gone idle, until the deadline. */
    fun await(label: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (!condition()) {
            check(SystemClock.uptimeMillis() < deadline) { "Timed out: $label" }
            instrumentation.waitForIdleSync()
            Thread.yield()
        }
    }

    companion object {
        private const val IAC = 255
        private const val SB = 250
        private const val SE = 240
        private const val WILL = 251
        private const val DONT = 254

        fun open(columns: Int = 80, rows: Int = 24): LoopbackTelnet {
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MokeApplication
            return LoopbackTelnet(app).also {
                try {
                    it.start(columns, rows)
                } catch (failure: Throwable) {
                    it.close()
                    throw failure
                }
            }
        }
    }
}
