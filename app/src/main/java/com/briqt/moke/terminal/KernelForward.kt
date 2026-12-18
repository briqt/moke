package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.ForwardLease
import com.briqt.moke.core.uniffi.TerminalHandle
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/** All waits run on the existing listener thread, outside the port registry lock. */
internal class KernelForward(
    private val session: TerminalHandle,
    private val scope: CoroutineScope,
    private val current: () -> Boolean,
) : ForwardClient {
    private val released = AtomicBoolean()
    override val alive: Boolean get() = !released.get() && current()

    override fun listener(socket: ServerSocket, target: PortForwards.Target): ForwardListener {
        val source = object : DirectSource {
            @Volatile var lease: ForwardLease? = null
            override val alive get() = this@KernelForward.alive && !socket.isClosed
            override fun openDirectTcpip(host: String, port: Int): RustDirectStream {
                check(alive && host == target.host && port == target.port)
                return RustDirectStream(runBlocking { checkNotNull(lease).open() })
            }
            override fun whileConnected(listener: ForwardListener, listen: () -> Unit) {
                if (!alive) return
                val borrowed = runBlocking { session.borrowForward(target.host, target.port.toUShort()) } ?: return
                lease = borrowed
                val watcher = scope.launch {
                    try { borrowed.ended() } finally { listener.close() }
                }
                try {
                    if (alive) listen()
                } finally {
                    lease = null
                    runBlocking { borrowed.release(); watcher.join() }
                    borrowed.close()
                }
            }
        }
        val delegate = DirectForwardListener(source, socket, target)
        return object : ForwardListener {
            override fun listen() = delegate.listen()
            override fun close() {
                delegate.close()
                source.lease?.let { lease -> scope.launch { runCatching { lease.release() } } }
            }
        }
    }

    fun release() { released.set(true) }
}
