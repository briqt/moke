package com.briqt.moke.terminal.sftp

/** Only a missing entry is absence. In particular, a failed lookup never authorizes a write. */
internal inline fun sftpStatOrNull(lookup: () -> SftpAttributes): SftpAttributes? = try {
    lookup()
} catch (failure: SftpStatusException) {
    if (failure.statusCode == SftpStatus.NO_SUCH_FILE) null else throw failure
}

internal fun readSftpStat(path: String, lookup: (String) -> SftpAttributes): RemoteStat? =
    sftpStatOrNull { lookup(path) }?.let { RemoteStat(it.size, it.mtime, it.type == SftpFileType.DIRECTORY) }
