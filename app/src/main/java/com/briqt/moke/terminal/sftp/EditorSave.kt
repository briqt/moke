package com.briqt.moke.terminal.sftp

import com.briqt.moke.core.uniffi.EffectiveTarget
import com.briqt.moke.core.uniffi.HostKeys
import com.briqt.moke.core.uniffi.PageDirectory
import com.briqt.moke.core.uniffi.SaveEvidence
import com.briqt.moke.core.uniffi.SaveLink
import com.briqt.moke.core.uniffi.SaveRequest
import com.briqt.moke.core.uniffi.SaveResult

/**
 * How a save ended, with the SHA-256 of the text it was given and, after a check, of the file it found. The digests
 * only word a question and never decide whether to write. [connection] is the one it ran on, for the answer to it.
 */
internal class SaveReply(
    val result: SaveResult, val draft: ByteArray? = null, val file: ByteArray? = null, val connection: ULong? = null,
)

/**
 * Where something was read: the connection as it was configured then, and the host keys it was made with. What was
 * listed also names its [directory], and is changed only while the path of that still leads to it.
 */
@ConsistentCopyVisibility
data class FileOrigin internal constructor(
    internal val target: EffectiveTarget, internal val server: HostKeys, internal val directory: PageDirectory? = null,
) {
    /** Not known to come from any server. As no server is that one, nothing can be changed by it. */
    internal constructor(target: EffectiveTarget) : this(target, HostKeys("", null))
}

/** Keep mutable binding records out of the viewer and its confirmation state. */
@ConsistentCopyVisibility
data class FileEvidence internal constructor(
    val path: String,
    val attributes: SftpAttributes?,
    val rawLink: String?,
    val resolvedLink: String?,
    val recreateMask: UInt?,
    /** Where the server said that the directory of [path] leads. A draft goes nowhere else unasked. */
    val folder: String? = null,
) {
    /** [draft] is the encoded text; a check never hands it on. */
    internal fun request(path: String, draft: ByteArray, reviewOnly: Boolean): SaveRequest {
        require(this.path == path)
        val attrs = attributes?.wire()
        val link = rawLink?.let { SaveLink(it, requireNotNull(resolvedLink)) }
        return SaveRequest(
            path, SaveEvidence(this.path, attrs, link, recreateMask, folder), if (reviewOnly) byteArrayOf() else draft, reviewOnly,
        )
    }

    internal fun snapshot(): RemoteFileSnapshot {
        val attrs = attributes ?: throw SftpStatusException(SftpStatus.NO_SUCH_FILE)
        return RemoteFileSnapshot(
            path, RemotePath.name(path), attrs.size ?: -1, attrs.mtime ?: -1,
            attrs.type == SftpFileType.DIRECTORY, rawLink != null,
            attrs.permissionsMask, permissionsOf(attrs, rawLink != null), this,
        )
    }
}

internal fun SaveEvidence.freeze() = FileEvidence(path, attrs?.attributes(), link?.raw, link?.resolved, recreateMask, folder)

internal fun permissionsOf(attrs: SftpAttributes, isLinkOverride: Boolean = false): String {
    val m = attrs.permissionsMask ?: return ""
    return buildString {
        append(
            when {
                isLinkOverride || attrs.type == SftpFileType.SYMLINK -> 'l'
                attrs.type == SftpFileType.DIRECTORY -> 'd'
                else -> '-'
            }
        )
        val bits = "rwxrwxrwx"
        for (i in 0 until 9) {
            append(if (m and (1 shl (8 - i)) != 0) bits[i] else '-')
        }
    }
}
