package com.briqt.moke.terminal.sftp

import com.briqt.moke.core.uniffi.SaveEvidence
import com.briqt.moke.core.uniffi.SaveLink
import com.briqt.moke.core.uniffi.SaveRequest
import com.briqt.moke.core.uniffi.SftpAttrs

/** Keep mutable binding records out of the viewer and its confirmation state. */
@ConsistentCopyVisibility
data class FileEvidence internal constructor(
    val path: String,
    val attributes: SftpAttributes?,
    val rawLink: String?,
    val resolvedLink: String?,
    val recreateMask: UInt?,
) {
    internal fun request(path: String, content: String, meta: DecodedText, reviewOnly: Boolean): SaveRequest {
        require(meta.canEdit && this.path == path)
        val attrs = attributes?.run { SftpAttrs(size?.toULong(), mtime?.toUInt(), uid, gid, mode) }
        val link = rawLink?.let { SaveLink(it, requireNotNull(resolvedLink)) }
        return SaveRequest(
            path, SaveEvidence(this.path, attrs, link, recreateMask),
            if (reviewOnly) byteArrayOf() else TextCodec.encodeText(content, meta.charset, meta.hasBom, meta.lineEnding),
            reviewOnly,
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

internal fun SaveEvidence.freeze() = FileEvidence(path, attrs?.attributes(), link?.raw, link?.resolved, recreateMask)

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
