package com.briqt.moke.terminal

import com.briqt.moke.core.uniffi.SshChannelRead
import com.briqt.moke.core.uniffi.SshPty
import com.briqt.moke.core.uniffi.SshShell
import com.briqt.moke.core.uniffi.SshStream
import com.briqt.moke.core.uniffi.SshStreamObserver
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

private const val READ_BYTES = 32 * 1024

/** SSH reports the size of the whole pane, while the view measures one cell. */
internal fun TerminalWindowSize.pty() = SshPty(
    columns.toUInt(), rows.toUInt(),
    columns.toUInt() * cellWidthPixels.coerceAtLeast(0).toUInt(),
    rows.toUInt() * cellHeightPixels.coerceAtLeast(0).toUInt(),
)

private class ChannelOutput(private val send: (ByteArray) -> Unit) : OutputStream() {
    override fun write(b: Int) = send(byteArrayOf(b.toByte()))

    override fun write(bytes: ByteArray, off: Int, len: Int) {
        if (off < 0 || len < 0 || off > bytes.size - len) throw IndexOutOfBoundsException()
        if (len == 0) return
        send(if (off == 0 && len == bytes.size) bytes else bytes.copyOfRange(off, off + len))
    }
}

internal class RustShell(private val shell: SshShell, private val hooks: RustSshHooks) : AutoCloseable {
    private val closed = AtomicBoolean()
    val outputStream: OutputStream = ChannelOutput { hooks.call { shell.write(it) } }

    fun read() = hooks.call { shell.read(READ_BYTES.toUInt()) }
    fun resize(size: TerminalWindowSize) = hooks.call { shell.resize(size.pty()) }

    override fun close() {
        if (closed.compareAndSet(false, true)) shell.use { it.cancel() }
    }
}

internal class RustDirectStream(private val stream: SshStream, private val hooks: RustSshHooks? = null) : AutoCloseable {
    private inline fun <T> call(block: () -> T): T = try {
        block()
    } catch (failure: com.briqt.moke.core.uniffi.SshException) {
        throw (hooks?.translate(failure) ?: java.io.IOException("Channel closed", failure))
    }
    private val closed = AtomicBoolean()
    val outputStream: OutputStream = ChannelOutput { call { stream.write(it) } }
    val inputStream = object : InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(bytes: ByteArray, off: Int, len: Int): Int {
            if (off < 0 || len < 0 || off > bytes.size - len) throw IndexOutOfBoundsException()
            if (len == 0) return 0
            return when (val result = call { stream.read(minOf(len, READ_BYTES).toUInt()) }) {
                is SshChannelRead.Data -> {
                    result.bytes.copyInto(bytes, off)
                    result.bytes.size
                }
                is SshChannelRead.Eof -> -1
            }
        }
    }

    fun observeEviction(abort: () -> Unit) = stream.observeEviction(object : SshStreamObserver {
        override fun onEviction() = abort()
    })

    val evicted: Boolean get() = stream.evicted()
    val peerClosedCleanly: Boolean get() = stream.peerClosedCleanly()

    fun shutdownWrite() = call { stream.shutdownWrite() }

    fun finish() {
        if (closed.compareAndSet(false, true)) stream.use { it.finish() }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) stream.use { it.cancel() }
    }
}
