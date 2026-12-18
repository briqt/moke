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

internal interface DirectSource {
    val alive: Boolean
    fun openDirectTcpip(host: String, port: Int): RustDirectStream
    fun whileConnected(listener: ForwardListener, listen: () -> Unit)
}

/** One loopback listener borrows the same direct-tcpip implementation on both transports. */
internal class DirectForwardListener(
    private val connection: DirectSource,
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
                        local.abort()
                        break
                    }
                    connection.openDirectTcpip(target.host, target.port)
                } catch (_: Exception) {
                    local.abort()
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
        opening.getAndSet(null)?.abort()
        clients.forEach { it.close() }
    }
}

/** A failed open or a truncated response must not look like a clean EOF. */
private fun Socket.abort() {
    try {
        setSoLinger(true, 0)
    } catch (_: IOException) {
        // Still close if a concurrent stop already retired the socket.
    }
    closeQuietly()
}

private fun Socket.closeQuietly() {
    try {
        close()
    } catch (_: IOException) {
        // The other endpoint may have closed concurrently.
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
    @Volatile private var earlyResponse = false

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
        pump(::upload)
        pump {
            channel.inputStream.copyTo(socket.getOutputStream(), 32 * 1024)
            remoteEof = true
            try {
                socket.shutdownOutput()
            } catch (_: IOException) {
                // The client may have closed after receiving the final byte.
            }
        }
    }

    private fun upload() {
        val input = socket.getInputStream()
        val buffer = ByteArray(32 * 1024)
        while (true) {
            // A local read failure always aborts. Only a failed remote write
            // can mean that a complete early response still needs draining.
            val n = input.read(buffer)
            try {
                if (n < 0) {
                    channel.shutdownWrite()
                    return
                }
                channel.outputStream.write(buffer, 0, n)
            } catch (failure: IOException) {
                if (!channel.peerClosedCleanly) throw failure
                earlyResponse = true
                return
            }
        }
    }

    // Either side may finish sending first and continue to receive the response.
    private fun pump(copy: () -> Unit) {
        thread(isDaemon = true, name = "moke-fwd-stream") {
            if (runCatching(copy).isFailure) {
                close()
            } else if (remaining.decrementAndGet() == 0) {
                if (earlyResponse) drainRequestTail()
                release(completed = true)
            }
        }
    }

    // Closing with unread request bytes can reset TCP even without SO_LINGER.
    // The response FIN has already been queued. Let the client observe it and
    // stop uploading, without keeping a worker forever if it ignores the FIN.
    private fun drainRequestTail() {
        if (!socket.isOutputShutdown) return
        try {
            val input = socket.getInputStream()
            val buffer = ByteArray(32 * 1024)
            val deadline = System.nanoTime() + 2_000_000_000L
            while (!closed.get()) {
                val leftMillis = (deadline - System.nanoTime()) / 1_000_000L
                if (leftMillis <= 0) return
                socket.soTimeout = leftMillis.toInt()
                if (input.read(buffer) < 0) return
            }
        } catch (_: IOException) {
            // The client disconnected or the bounded drain timed out.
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
            if (evicted || !remoteEof) socket.abort() else socket.closeQuietly()
        } finally {
            finished(this)
            if (completed) channel.finish() else channel.close()
        }
    }
}
