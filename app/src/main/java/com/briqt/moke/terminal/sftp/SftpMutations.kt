package com.briqt.moke.terminal.sftp

import java.io.IOException

internal class SftpEntryExistsException(message: String) : IOException(message)

internal sealed interface RenameValidation {
    data object NoOp : RenameValidation
    data object Invalid : RenameValidation
    data class Valid(val newName: String) : RenameValidation
}

internal fun isSafeWireEntryName(name: String): Boolean =
    name.isNotEmpty() &&
        name != "." &&
        name != ".." &&
        '/' !in name &&
        '\u0000' !in name

internal fun isValidEntryName(raw: String): Boolean {
    val cleaned = raw.trim()
    return isSafeWireEntryName(cleaned) &&
        cleaned.none { it in "\r\n" } &&
        validUploadName(cleaned)
}

internal fun validateEntryRename(currentName: String, rawNewName: String): RenameValidation {
    if (!isValidEntryName(rawNewName)) return RenameValidation.Invalid
    val cleaned = rawNewName.trim()
    return if (cleaned == currentName) RenameValidation.NoOp else RenameValidation.Valid(cleaned)
}
