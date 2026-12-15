package com.briqt.moke.terminal.sftp

import java.io.IOException

/** SFTP status numbers. The v3 decoder maps unknown and extended codes to FAILURE. */
internal object SftpStatus {
    const val NO_SUCH_FILE = 2u
    const val PERMISSION_DENIED = 3u
    const val FAILURE = 4u
    const val BAD_MESSAGE = 5u
    const val NO_CONNECTION = 6u
    const val CONNECTION_LOST = 7u
    const val OP_UNSUPPORTED = 8u
    const val NO_SUCH_PATH = 10u
    const val FILE_ALREADY_EXISTS = 11u
}

internal class SftpStatusException(val statusCode: UInt, message: String = "SFTP status $statusCode") : IOException(message)

internal enum class SftpOpenMode(val flag: Int) {
    READ(1), WRITE(2), CREAT(8), TRUNC(16), EXCL(32),
}

internal enum class SftpFileType { REGULAR, DIRECTORY, SYMLINK, OTHER }

/** Missing ownership or mode must remain distinguishable from an explicit zero. */
data class SftpAttributes(
    val size: Long? = null,
    val mtime: Long? = null,
    val uid: UInt? = null,
    val mode: UInt? = null,
    val gid: UInt? = null,
) {
    internal val type: SftpFileType
        get() = when (mode?.and(0xf000u)) {
            0x8000u -> SftpFileType.REGULAR
            0x4000u -> SftpFileType.DIRECTORY
            0xa000u -> SftpFileType.SYMLINK
            else -> SftpFileType.OTHER
        }

    val permissionsMask: Int? get() = mode?.toInt()?.and(0xfff)
}

internal data class SftpEntry(val name: String, val attributes: SftpAttributes)
