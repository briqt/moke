package com.briqt.moke.terminal

import android.util.Log
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** A borrowed connection. Stopping one listener must not close the connection. */
interface ForwardClient {
    val alive: Boolean
    fun listener(socket: ServerSocket, target: PortForwards.Target): ForwardListener
}

interface ForwardListener : AutoCloseable {
    fun listen()
}

/** One loopback listener borrows the same direct-tcpip implementation on both transports. */
internal class DirectForwardListener(
    private val connection: RustSshConnection,
    private val socket: ServerSocket,
    private val target: PortForwards.Target,
) : ForwardListener {
    private val clients = ConcurrentHashMap.newKeySet<ForwardPipe>()
    private val opening = AtomicReference<Socket?>()

    override fun listen() {
        connection.whileConnected(this) {
            while (!socket.isClosed && connection.alive) {
                val local = socket.accept()
                opening.set(local)
                val channel = try {
                    if (socket.isClosed) {
                        local.close()
                        break
                    }
                    connection.openDirectTcpip(target.host, target.port)
                } catch (_: Exception) {
                    local.close()
                    continue
                } finally {
                    opening.set(null)
                }
                val pipe = ForwardPipe(local, channel) { clients.remove(it) }
                clients.add(pipe)
                if (socket.isClosed || !connection.alive) pipe.close() else pipe.start()
            }
        }
    }

    override fun close() {
        socket.close()
        opening.getAndSet(null)?.close()
        clients.forEach { it.close() }
    }
}

private val evictionCount = AtomicLong()

private class ForwardPipe(
    private val socket: Socket,
    private val channel: RustDirectStream,
    private val finished: (ForwardPipe) -> Unit,
) : AutoCloseable {
    private val closed = AtomicBoolean()
    private val remaining = AtomicInteger(2)
    @Volatile private var remoteEof = false

    fun start() {
        try {
            // Both pumps can be inside local socket I/O when the remote stream is evicted.
            channel.observeEviction(::close)
        } catch (_: IllegalStateException) {
            // Listener shutdown may already have released the native handle.
            close()
            return
        }
        if (closed.get()) return
        pump {
            socket.getInputStream().copyTo(channel.outputStream, 32 * 1024)
            channel.shutdownWrite()
        }
        pump {
            channel.inputStream.copyTo(socket.getOutputStream(), 32 * 1024)
            remoteEof = true
            socket.shutdownOutput()
        }
    }

    // Either side may finish sending first and continue to receive the response.
    private fun pump(copy: () -> Unit) {
        thread(isDaemon = true, name = "moke-fwd-stream") {
            if (runCatching(copy).isFailure) close()
            else if (remaining.decrementAndGet() == 0) release(completed = true)
        }
    }

    override fun close() = release(completed = false)

    private fun release(completed: Boolean) {
        if (!closed.compareAndSet(false, true)) return
        try {
            // Listener shutdown or the other pump can win the race with a
            // failed read. Only a fully copied remote EOF permits a clean FIN.
            val evicted = channel.evicted
            if (evicted) Log.w("moke", "Forward buffer eviction: type=direct-tcpip count=${evictionCount.incrementAndGet()}")
            if (evicted || !remoteEof) socket.setSoLinger(true, 0)
        } catch (_: IOException) {
            // Still release the socket if it no longer accepts option changes.
        } finally {
            try {
                socket.close()
            } catch (_: IOException) {
                // The other endpoint may have closed concurrently.
            } finally {
                finished(this)
                if (completed) channel.finish() else channel.close()
            }
        }
    }
}
