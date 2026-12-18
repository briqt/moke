package com.briqt.moke.terminal

import android.util.Log
import com.briqt.moke.core.uniffi.SshConnection
import com.briqt.moke.core.uniffi.SshExecHandle
import com.briqt.moke.terminal.sftp.RustSftpClient
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** An owned connection can run several commands but never replays one. */
internal class RustSshConnection(
    private val connection: SshConnection,
    private val hooks: RustSshHooks,
) : ControlConnection, DirectSource {
    private val closed = AtomicBoolean()
    override val exec = SshExec { RustExecChannel(hooks.call { connection.openExec() }, hooks) }

    @Volatile private var watcherEnded = false
    override val alive: Boolean get() = !closed.get() && !watcherEnded && runCatching { connection.alive() }.getOrDefault(false)

    override val receivedBytes: ULong get() = runCatching { connection.receivedBytes() }.getOrDefault(0uL)

    override fun ping(): Boolean = alive && runCatching { connection.ping() }.getOrDefault(false)

    fun openShell(size: TerminalWindowSize, command: String?): RustShell =
        RustShell(hooks.call { connection.openShell(size.pty(), command) }, hooks)

    override fun openDirectTcpip(host: String, port: Int): RustDirectStream {
        require(port in 1..65535)
        return RustDirectStream(hooks.call { connection.openDirectTcpip(host, port.toUShort()) }, hooks)
    }

    fun openSftp(): RustSftpClient = RustSftpClient(hooks.call { connection.openSftp() }, hooks)

    private val listeners = ConcurrentHashMap.newKeySet<ForwardListener>()
    private val watching = AtomicBoolean()

    override fun listener(socket: ServerSocket, target: PortForwards.Target): ForwardListener =
        DirectForwardListener(this, socket, target)

    // A control route can drop with no channel reader active and every listener in accept().
    // Use one passive waiter for the route, regardless of the number of ports.
    private fun watchDisconnect() {
        if (!watching.compareAndSet(false, true)) return
        thread(isDaemon = true, name = "moke-fwd-disconnect") {
            try {
                if (!closed.get()) connection.waitDisconnected()
            } catch (_: Exception) {
                if (!closed.get()) Log.w("moke", "SSH disconnect watcher failed")
            } finally {
                watcherEnded = true
                closeListeners()
            }
        }
    }

    private fun closeListeners() {
        for (listener in listeners) {
            try {
                listener.close()
            } catch (_: Exception) {
                // One failed close must not strand the other listeners.
            }
        }
    }

    override fun whileConnected(listener: ForwardListener, listen: () -> Unit) {
        listeners.add(listener)
        try {
            watchDisconnect()
            if (alive) listen()
        } finally {
            listeners.remove(listener)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            connection.use { it.disconnect() }
        } finally {
            closeListeners()
        }
    }
}

private class RustExecChannel(
    private val handle: SshExecHandle,
    private val hooks: RustSshHooks,
) : SshExecChannel {
    private val closed = AtomicBoolean()

    override fun run(command: String, timeoutSeconds: Long, readStderr: Boolean): SshExecOutcome {
        require(timeoutSeconds >= 0)
        val result = hooks.call { handle.run(command, timeoutSeconds.toULong(), readStderr) }
        return if (result.stillOpen) SshExecOutcome.StillOpen
        else SshExecOutcome.Closed(result.exitStatus?.toInt(), result.stdout, result.stderr)
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) handle.use { it.cancel() }
    }
}
