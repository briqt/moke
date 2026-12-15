package com.briqt.moke.terminal.sftp

import java.io.Closeable

private const val GROUP_AND_OTHERS = 0b000_111_111

internal fun SftpAttributes.isPrivate(type: SftpFileType): Boolean =
    uid != null && gid != null && this.type == type && permissionsMask?.and(GROUP_AND_OTHERS) == 0

internal inline fun <T> verifyAttachmentPath(directory: String, read: () -> T): T = try {
    read()
} catch (e: Exception) {
    throw UnsafeAttachmentDirectory(directory, e)
}

/** Close even on failed verification. Only verified paths are safe for rollback, including on close failure. */
internal fun Closeable.writePrivateAttachment(
    directory: String,
    fileAttributes: () -> SftpAttributes,
    directoryAttributes: () -> SftpAttributes,
    remove: () -> Unit,
    write: () -> Unit,
) {
    var verified = false
    try {
        use {
            val safe = verifyAttachmentPath(directory) {
                val file = fileAttributes()
                val dir = directoryAttributes()
                file.isPrivate(SftpFileType.REGULAR) && dir.isPrivate(SftpFileType.DIRECTORY) && file.uid == dir.uid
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
