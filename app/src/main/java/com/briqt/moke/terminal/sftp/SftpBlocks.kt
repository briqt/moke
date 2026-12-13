package com.briqt.moke.terminal.sftp

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Bound each native transfer independently of the on-wire packet size. */
internal const val SFTP_BLOCK_BYTES = 512 * 1024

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
