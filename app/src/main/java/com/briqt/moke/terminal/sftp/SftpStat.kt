package com.briqt.moke.terminal.sftp

import java.io.IOException

internal sealed interface SftpLookup {
    data object Missing : SftpLookup
    data class Present(val attrs: SftpAttributes) : SftpLookup
    data class LookupError(val reason: IOException) : SftpLookup
}

internal inline fun lookupEntry(lstat: () -> SftpAttributes): SftpLookup = try {
    SftpLookup.Present(lstat())
} catch (failure: IOException) {
    if (failure is SftpStatusException && failure.statusCode == SftpStatus.NO_SUCH_FILE) {
        SftpLookup.Missing
    } else {
        SftpLookup.LookupError(failure)
    }
}

internal inline fun sftpStatOrNull(lstat: () -> SftpAttributes): SftpAttributes? =
    when (val result = lookupEntry(lstat)) {
        SftpLookup.Missing -> null
        is SftpLookup.Present -> result.attrs
        is SftpLookup.LookupError -> throw result.reason
    }

/** The transfer planner uses negative placeholders. Never use them as save evidence. */
internal fun readSftpStat(
    path: String,
    lstat: (String) -> SftpAttributes,
    stat: (String) -> SftpAttributes,
): RemoteStat? {
    val entry = sftpStatOrNull { lstat(path) } ?: return null
    val attrs = if (entry.type == SftpFileType.SYMLINK) stat(path) else entry
    return RemoteStat(attrs.size ?: -1, attrs.mtime ?: -1, attrs.type == SftpFileType.DIRECTORY)
}
