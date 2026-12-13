package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.SshConnection
import com.briqt.moke.core.uniffi.SshExecHandle
import com.briqt.moke.terminal.sftp.RustSftpClient
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** An owned connection can run several commands but never replays one. */
internal class RustSshConnection(
    private val connection: SshConnection,
    private val hooks: RustSshHooks,
) : AutoCloseable {
    private val closed = AtomicBoolean()
    val exec = SshExec { RustExecChannel(hooks.call { connection.openExec() }, hooks) }

    val alive: Boolean get() = !closed.get() && runCatching { connection.alive() }.getOrDefault(false)

    fun openShell(size: TerminalWindowSize, command: String?): RustShell =
        RustShell(hooks.call { connection.openShell(size.pty(), command) }, hooks)

    fun openDirectTcpip(host: String, port: Int): RustDirectStream {
        require(port in 1..65535)
        return RustDirectStream(hooks.call { connection.openDirectTcpip(host, port.toUShort()) }, hooks)
    }

    fun openSftp(): RustSftpClient = RustSftpClient(hooks.call { connection.openSftp() }, hooks)

    private val listeners = ConcurrentHashMap.newKeySet<ForwardListener>()

    /** Wake blocked loopback accepts when the owning terminal exits. */
    fun whileConnected(listener: ForwardListener, listen: () -> Unit) {
        listeners.add(listener)
        try {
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
            listeners.forEach { runCatching { it.close() } }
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
