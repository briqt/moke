package com.briqt.moke.terminal.sftp

import com.briqt.moke.core.uniffi.uploadBatchBytes
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Bound each native transfer independently of the on-wire packet size. */
internal val SFTP_BLOCK_BYTES = uploadBatchBytes().toInt()

internal fun downloadBlocks(
    sink: OutputStream,
    offset: Long,
    onProgress: (Long) -> Unit,
    cancelled: () -> Boolean,
    read: (Long, Int) -> ByteArray,
): Long {
    var pos = offset
    while (!cancelled()) {
        val bytes = read(pos, SFTP_BLOCK_BYTES)
        if (bytes.isEmpty()) {
            sink.flush()
            break
        }
        if (bytes.size > SFTP_BLOCK_BYTES) throw IOException("Unexpected read length")
        if (cancelled()) break
        sink.write(bytes)
        pos += bytes.size
        onProgress(pos)
    }
    return pos
}

/** Providers can return short reads. Count a block only once its write has been acknowledged. */
internal fun uploadBlocks(
    source: InputStream,
    offset: Long,
    onProgress: (Long) -> Unit,
    cancelled: () -> Boolean,
    write: (Long, ByteArray) -> Unit,
): Long {
    val buffer = ByteArray(SFTP_BLOCK_BYTES)
    var pos = offset
    while (true) {
        var count = 0
        while (count < buffer.size) {
            if (cancelled()) return pos
            val read = source.read(buffer, count, buffer.size - count)
            if (read < 0) break
            if (read == 0) throw IOException("No progress reading upload source")
            count += read
        }
        if (count == 0 || cancelled()) return pos
        write(pos, if (count == buffer.size) buffer else buffer.copyOf(count))
        pos += count
        onProgress(pos)
        if (count < buffer.size) return pos
    }
}

internal fun writeContent(bytes: ByteArray, write: (Long, ByteArray) -> Unit) {
    var pos = 0
    while (pos < bytes.size) {
        val end = pos + minOf(SFTP_BLOCK_BYTES, bytes.size - pos)
        write(pos.toLong(), if (end == bytes.size && pos == 0) bytes else bytes.copyOfRange(pos, end))
        pos = end
    }
}

/** Only a failed exclusive OPEN can be a name collision. Never relabel a later WRITE or CLOSE failure. */
internal fun <T> openUpload(
    modes: Set<SftpOpenMode>,
    exists: () -> Boolean,
    open: () -> T,
): T = try {
    open()
} catch (error: SftpStatusException) {
    if (SftpOpenMode.EXCL in modes && (error.statusCode == SftpStatus.FILE_ALREADY_EXISTS ||
        (error.statusCode == SftpStatus.FAILURE && runCatching(exists).getOrDefault(false)))
    ) {
        throw SftpEntryExistsException(error.message.orEmpty())
    }
    throw error
}

internal class UploadTargetChanged : IOException("Upload target changed")

/** Position the source at the checkpoint and retain its preceding bytes only for a tail repair. */
internal fun positionUpload(
    input: InputStream,
    offset: Long,
    rewind: Boolean,
    skip: (InputStream, Long) -> Unit,
): ByteArray? {
    val length = if (rewind) minOf(4096L, offset).toInt() else 0
    if (offset > length) skip(input, offset - length)
    if (!rewind) return null
    return ByteArray(length).also { DataInputStream(input).readFully(it) }
}

/** Kept only for a live upload. A longer remote file alone does not prove we wrote the extra bytes. */
internal class UploadBatch {
    private var pending: LongRange? = null

    fun write(offset: Long, bytes: ByteArray, send: (Long, ByteArray) -> Unit) {
        pending = offset..Math.addExact(offset, bytes.size.toLong())
        send(offset, bytes)
        pending = null
    }

    fun canRewind(offset: Long, size: Long): Boolean =
        pending?.let { it.first == offset && size > offset && size <= it.last } == true

    /** Recheck the opened handle before shrinking only the unconfirmed tail. */
    fun rewind(offset: Long, expected: Long, attrs: SftpAttributes, truncate: (Long) -> Unit) {
        if (!canRewind(offset, expected) || attrs.type != SftpFileType.REGULAR || attrs.size != expected) {
            throw UploadTargetChanged()
        }
        truncate(offset)
        pending = null
    }
}
