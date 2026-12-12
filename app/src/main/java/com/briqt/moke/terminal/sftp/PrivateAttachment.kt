package com.briqt.moke.terminal.sftp

import java.io.Closeable
import net.schmizz.sshj.sftp.FileAttributes
import net.schmizz.sshj.sftp.FileMode

private const val GROUP_AND_OTHERS = 0b000_111_111

internal fun FileAttributes.isPrivate(type: FileMode.Type): Boolean =
    has(FileAttributes.Flag.UIDGID) && has(FileAttributes.Flag.MODE) &&
        mode.type == type && mode.permissionsMask and GROUP_AND_OTHERS == 0

internal inline fun <T> verifyAttachmentPath(directory: String, read: () -> T): T = try {
    read()
} catch (e: Exception) {
    throw UnsafeAttachmentDirectory(directory, e)
}

/** Close even on failed verification. Only verified paths are safe for rollback, including on close failure. */
internal fun Closeable.writePrivateAttachment(
    directory: String,
    fileAttributes: () -> FileAttributes,
    directoryAttributes: () -> FileAttributes,
    remove: () -> Unit,
    write: () -> Unit,
) {
    var verified = false
    try {
        use {
            val safe = verifyAttachmentPath(directory) {
                val file = fileAttributes()
                val dir = directoryAttributes()
                file.isPrivate(FileMode.Type.REGULAR) && dir.isPrivate(FileMode.Type.DIRECTORY) && file.uid == dir.uid
            }
            if (!safe) throw UnsafeAttachmentDirectory(directory)
            verified = true
            write()
        }
    } catch (e: Throwable) {
        if (verified) runCatching(remove).exceptionOrNull()?.let(e::addSuppressed)
        throw e
    }
}
