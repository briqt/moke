package com.briqt.moke.terminal.sftp

import com.briqt.moke.core.uniffi.SftpAttrs
import com.briqt.moke.core.uniffi.SftpClient
import com.briqt.moke.core.uniffi.SftpFile
import com.briqt.moke.terminal.RustSshHooks
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/** UID and GID form a single optional field in SFTP v3. Never infer ownership from defaults. */
internal fun SftpAttrs.attributes(): SftpAttributes {
    val length = size?.toLong() ?: 0L
    if (length < 0) throw IOException("Invalid remote file size")
    return SftpAttributes(length, mtime?.toLong() ?: 0L, uid?.takeIf { gid != null }, mode)
}

/** One subsystem on an authenticated SSH connection. Shutdown is independent of open file handles. */
internal class RustSftpClient(
    private val client: SftpClient,
    private val hooks: RustSshHooks,
) : Closeable {
    private val closed = AtomicBoolean()

    fun canonicalize(path: String) = hooks.call { client.canonicalize(path) }
    fun ls(path: String) = hooks.call {
        client.listDir(path).map { SftpEntry(it.name, it.attrs.attributes()) }
    }
    fun stat(path: String) = hooks.call { client.stat(path).attributes() }
    fun lstat(path: String) = hooks.call { client.lstat(path).attributes() }
    fun mkdir(path: String, permissions: Int? = null) = hooks.call { client.mkdir(path, permissions?.toUInt()) }
    fun rmdir(path: String) = hooks.call { client.rmdir(path) }
    fun rm(path: String) = hooks.call { client.remove(path) }
    fun chmod(path: String, permissions: Int) = hooks.call { client.chmod(path, permissions.toUInt()) }
    fun rename(old: String, new: String, overwrite: Boolean = false) = hooks.call { client.rename(old, new, overwrite) }

    fun open(path: String, modes: Set<SftpOpenMode>, permissions: Int? = null): RustSftpFile {
        val flags = modes.fold(0) { flags, mode -> flags or mode.flag }
        return RustSftpFile(hooks.call { client.open(path, flags.toUInt(), permissions?.toUInt()) }, hooks)
    }

    fun abort() {
        if (closed.compareAndSet(false, true)) client.use { it.abort() }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) client.use { it.shutdown() }
    }
}

internal class RustSftpFile(private val file: SftpFile, private val hooks: RustSshHooks) : Closeable {
    private val closed = AtomicBoolean()

    fun fetchAttributes() = hooks.call { file.stat().attributes() }

    fun read(offset: Long, length: Int): ByteArray {
        require(offset >= 0 && length >= 0)
        return hooks.call { file.readAt(offset.toULong(), length.toUInt()) }
    }

    fun write(offset: Long, data: ByteArray) {
        require(offset >= 0)
        hooks.call { file.writeAt(offset.toULong(), data) }
    }

    fun rewindUpload(offset: Long, expected: Long, sample: ByteArray): Boolean =
        hooks.call { file.rewindUpload(offset.toULong(), expected.toULong(), sample) }

    fun setLength(length: Long) {
        require(length >= 0)
        hooks.call { file.setLen(length.toULong()) }
    }

    override fun close() {
        // A successful write also requires the server to acknowledge CLOSE.
        if (closed.compareAndSet(false, true)) file.use { hooks.call { it.finish() } }
    }
}
