package com.briqt.moke.terminal

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.concurrent.TimeUnit
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.connection.channel.direct.Session

/** sshj backend for [SshExec]: the session is released by close(), the command inside run(). */
private class SshjExecChannel(private val session: Session) : SshExecChannel {
    override fun run(command: String, timeoutSeconds: Long, readStderr: Boolean): SshExecOutcome =
        session.exec(command).use { child ->
            child.join(timeoutSeconds, TimeUnit.SECONDS)
            if (child.isOpen) SshExecOutcome.StillOpen
            else SshExecOutcome.Closed(
                child.exitStatus,
                readBoundedUtf8(child.inputStream),
                if (readStderr) readBoundedUtf8(child.errorStream) else null,
            )
        }

    override fun close() = session.close()
}

internal fun SSHClient.execChannels(): SshExec = SshExec { SshjExecChannel(startSession()) }

/** Whole output or null: one byte over [limit] or any malformed UTF-8 rejects it rather than truncating. */
internal fun readBoundedUtf8(input: InputStream, limit: Int = SSH_EXEC_OUTPUT_LIMIT): String? {
    require(limit >= 0)
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(4096)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        if (count > limit - output.size()) return null
        output.write(buffer, 0, count)
    }
    return runCatching {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(output.toByteArray())).toString()
    }.getOrNull()
}
