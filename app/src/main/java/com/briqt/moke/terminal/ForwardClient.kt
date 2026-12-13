package com.briqt.moke.terminal

import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.SSHException
import net.schmizz.sshj.connection.channel.direct.Parameters

/** A borrowed connection. Stopping one listener must not close the connection. */
interface ForwardClient {
    val alive: Boolean
    fun listener(socket: ServerSocket, target: PortForwards.Target): ForwardListener
}

interface ForwardListener : AutoCloseable {
    fun listen()
}

internal class ControlForwardClient(private val client: SSHClient) : ForwardClient {
    override val alive: Boolean get() = client.isConnected && client.isAuthenticated

    override fun listener(socket: ServerSocket, target: PortForwards.Target): ForwardListener {
        val params = Parameters(socket.inetAddress.hostAddress, socket.localPort, target.host, target.port)
        val listener = client.newLocalPortForwarder(params, socket)
        return object : ForwardListener {
            override fun listen() {
                while (alive && !socket.isClosed && !Thread.currentThread().isInterrupted) {
                    try {
                        listener.listen()
                        return
                    } catch (_: SSHException) {
                        // A single refused channel must not retire a healthy listener.
                    }
                }
            }
            override fun close() = listener.close()
        }
    }
}

/** Keep the loopback listener and its lifetime in PortForwards, borrowing the terminal's SSH route. */
internal class ShellForwardClient(private val connection: RustSshConnection) : ForwardClient {
    override val alive: Boolean get() = connection.alive

    override fun listener(socket: ServerSocket, target: PortForwards.Target): ForwardListener =
        object : ForwardListener {
            private val clients = ConcurrentHashMap.newKeySet<ForwardPipe>()
            private val opening = AtomicReference<Socket?>()

            override fun listen() {
                connection.whileConnected(this) {
                    while (!socket.isClosed && alive) {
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
                        if (socket.isClosed || !alive) pipe.close() else pipe.start()
                    }
                }
            }

            override fun close() {
                socket.close()
                opening.getAndSet(null)?.close()
                clients.forEach { it.close() }
            }
        }
}

private class ForwardPipe(
    private val socket: Socket,
    private val channel: RustDirectStream,
    private val finished: (ForwardPipe) -> Unit,
) : AutoCloseable {
    private val closed = AtomicBoolean()
    private val remaining = AtomicInteger(2)

    fun start() {
        pump {
            socket.getInputStream().copyTo(channel.outputStream, 32 * 1024)
            channel.shutdownWrite()
        }
        pump {
            channel.inputStream.copyTo(socket.getOutputStream(), 32 * 1024)
            socket.shutdownOutput()
        }
    }

    // Either side may finish sending first and continue to receive the response.
    private fun pump(copy: () -> Unit) {
        thread(isDaemon = true, name = "moke-fwd-stream") {
            if (runCatching(copy).isFailure || remaining.decrementAndGet() == 0) close()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        finished(this)
        try {
            socket.close()
        } finally {
            channel.close()
        }
    }
}
