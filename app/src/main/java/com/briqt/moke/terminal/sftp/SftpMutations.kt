package com.briqt.moke.terminal.sftp

import java.io.IOException
import java.util.EnumSet
import net.schmizz.sshj.sftp.FileMode
import net.schmizz.sshj.sftp.OpenMode
import net.schmizz.sshj.sftp.Response.StatusCode
import net.schmizz.sshj.sftp.SFTPException

internal fun <C, T> runMutationWithPrecheck(
    client: () -> C,
    isClosed: () -> Boolean,
    resetConnection: () -> Unit,
    precheckReadOnly: (C) -> Unit,
    mutateOnce: (C) -> T,
): T {
    val active = try {
        client().also(precheckReadOnly)
    } catch (t: Exception) {
        if (isClosed() || !shouldRetrySftpBrowse(t) || isLiveServerSftpStatus(t)) throw t
        resetConnection()
        client().also(precheckReadOnly)
    }
    return mutateOnce(active)
}

internal const val MAX_DELETE_DEPTH = 64

internal class SftpEntryExistsException(message: String) : IOException(message)

internal fun createEmptyFileOpenModes(): EnumSet<OpenMode> =
    EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.EXCL)

internal interface SftpCreateFileOps {
    fun lstatExists(path: String): Boolean
    fun createExclusiveEmpty(path: String, modes: EnumSet<OpenMode>)
    fun statSnapshot(path: String): RemoteFileSnapshot
}

internal fun performCreateEmptyFile(
    ops: SftpCreateFileOps,
    dirPath: String,
    rawName: String,
    existsMessage: String,
): RemoteFileSnapshot {
    require(isValidEntryName(rawName)) { "Invalid entry name" }
    val cleaned = rawName.trim()
    require(validUploadName(cleaned)) { "Invalid entry name" }
    val targetPath = RemotePath.join(dirPath, cleaned)
    if (ops.lstatExists(targetPath)) {
        throw SftpEntryExistsException(existsMessage)
    }
    try {
        ops.createExclusiveEmpty(targetPath, createEmptyFileOpenModes())
    } catch (e: SFTPException) {
        if (e.statusCode == StatusCode.FILE_ALREADY_EXISTS ||
            (e.statusCode == StatusCode.FAILURE && runCatching { ops.lstatExists(targetPath) }.getOrDefault(false))
        ) {
            throw SftpEntryExistsException(existsMessage)
        }
        throw e
    }
    return ops.statSnapshot(targetPath)
}

internal data class RawDirEntry(
    val name: String,
    val type: FileMode.Type,
)

internal interface SftpMutationOps {
    fun renameNoOverwrite(oldPath: String, newPath: String)
    fun rm(path: String)
    fun rmdir(path: String)
    fun listRaw(dir: String): List<RawDirEntry>
}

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

internal fun renamePaths(parentDir: String, currentName: String, newName: String): Pair<String, String> {
    require(isSafeWireEntryName(currentName)) { "Invalid current entry name" }
    require(isValidEntryName(newName) && newName == newName.trim()) { "Invalid entry name" }
    return RemotePath.join(parentDir, currentName) to RemotePath.join(parentDir, newName)
}

internal fun performRename(
    ops: SftpMutationOps,
    parentDir: String,
    currentName: String,
    newName: String,
): String {
    val (oldPath, newPath) = renamePaths(parentDir, currentName, newName)
    if (oldPath == newPath) return newPath
    ops.renameNoOverwrite(oldPath, newPath)
    return newPath
}

/**
 * Deletes an SFTP entry safely:
 * - Symlinks (even when pointing to a directory, where [isDir] is true and [isLink] is true)
 *   are ALWAYS removed with [SftpMutationOps.rm] on the link itself, never traversed.
 * - Regular/special files are removed with [SftpMutationOps.rm].
 * - Real directories are deleted recursively post-order using raw `ls` entry types without `stat`
 *   following child symlinks, bounded to [maxDepth].
 */
internal fun performDelete(
    ops: SftpMutationOps,
    path: String,
    isDir: Boolean,
    isLink: Boolean,
    maxDepth: Int = MAX_DELETE_DEPTH,
) {
    if (isLink || !isDir) {
        ops.rm(path)
        return
    }
    deleteDirectoryRecursive(ops, path, depth = 0, maxDepth = maxDepth)
}

private fun deleteDirectoryRecursive(
    ops: SftpMutationOps,
    dir: String,
    depth: Int,
    maxDepth: Int,
) {
    if (depth >= maxDepth) {
        throw IOException("Maximum directory recursion depth ($maxDepth) exceeded")
    }
    val entries = ops.listRaw(dir)
    for (child in entries) {
        if (child.name == "." || child.name == "..") continue
        if (!isSafeWireEntryName(child.name)) {
            throw IOException("Invalid remote directory entry name")
        }
        val childPath = RemotePath.join(dir, child.name)
        if (child.type == FileMode.Type.DIRECTORY) {
            deleteDirectoryRecursive(ops, childPath, depth + 1, maxDepth)
        } else {
            ops.rm(childPath)
        }
    }
    ops.rmdir(dir)
}
