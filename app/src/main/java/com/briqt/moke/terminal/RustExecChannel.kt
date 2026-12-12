package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.SshConnection
import com.briqt.moke.core.uniffi.SshExecHandle
import com.briqt.moke.terminal.sftp.RustSftpClient
import java.util.concurrent.atomic.AtomicBoolean

/** An owned connection can run several commands but never replays one. */
internal class RustExecConnection(
    private val connection: SshConnection,
    private val hooks: RustSshHooks,
) : AutoCloseable {
    private val closed = AtomicBoolean()
    val exec = SshExec { RustExecChannel(hooks.call { connection.openExec() }, hooks) }

    fun openSftp(): RustSftpClient = RustSftpClient(hooks.call { connection.openSftp() }, hooks)

    override fun close() {
        if (closed.compareAndSet(false, true)) connection.use { it.disconnect() }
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
