package com.briqt.moke.terminal.sftp

import androidx.annotation.StringRes
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.SftpAttrs
import com.briqt.moke.data.RouteUnavailable
import com.briqt.moke.net.NetworkException
import com.briqt.moke.net.RecoveryKind
import com.briqt.moke.net.causeChain
import com.briqt.moke.net.recovery
import com.briqt.moke.terminal.SshIdentityException
import com.briqt.moke.terminal.TailscaleSshAuthException
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException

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

    @StringRes
    fun text(status: UInt): Int = when (status) {
        NO_SUCH_FILE -> R.string.transfer_remote_missing
        PERMISSION_DENIED -> R.string.sftp_permission_denied
        NO_CONNECTION, CONNECTION_LOST -> R.string.ssh_connection_reset
        FILE_ALREADY_EXISTS -> R.string.files_create_exists
        OP_UNSUPPORTED -> R.string.sftp_unsupported
        else -> R.string.sftp_operation_failed
    }
}

internal class SftpStatusException(val statusCode: UInt, message: String? = null) : IOException(message)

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

/** UID and GID form a single optional field in SFTP v3. Never infer ownership from defaults. */
internal fun SftpAttrs.attributes(): SftpAttributes {
    val length = size?.toLong()
    if (length != null && length < 0) throw IOException()
    return SftpAttributes(length, mtime?.toLong(), uid, mode, gid)
}

internal fun SftpAttributes.wire() = SftpAttrs(size?.toULong(), mtime?.toUInt(), uid, gid, mode)

internal class DirectoryPreviewException : IOException()

/** A rejected identity, approval or route needs explicit recovery. */
internal fun shouldRetrySftpBrowse(failure: Throwable): Boolean =
    failure.causeChain().none {
        it is SshIdentityException || it is TailscaleSshAuthException || it is RouteUnavailable ||
            it is CancellationException || it is DirectoryPreviewException ||
            (it is NetworkException && it.recovery?.kind != RecoveryKind.RETRY)
    }

/** True when an SFTP status error came from a live server response rather than a broken transport. */
internal fun isMissingSftpPath(t: Throwable): Boolean =
    generateSequence(t) { it.cause }.take(8).any { it is SftpStatusException && it.statusCode == SftpStatus.NO_SUCH_FILE }

internal fun isLiveServerSftpStatus(t: Throwable): Boolean =
    t is SftpStatusException &&
        t.statusCode != SftpStatus.NO_CONNECTION &&
        t.statusCode != SftpStatus.CONNECTION_LOST

/** 远端目录里的一项。[mtime] 是 epoch 秒（SFTP 协议口径）。 */
data class RemoteEntry(
    val name: String,
    val path: String,
    val isDir: Boolean,
    val isLink: Boolean,
    val size: Long,
    val mtime: Long,
    /** rwxr-xr-x 形式；解析不出时为空串。 */
    val permissions: String,
    /** 从哪个目标、哪台服务器列出来的；页面换了目标，就不能再对它做任何操作，换了服务器，就不能再改动它。 */
    val origin: FileOrigin?,
    /** 服务器给出的类型与权限。删除前要与那时的类型一致；没给就为空。 */
    val mode: UInt? = null,
)

/** 一次列目录的结果。空目录也知道是谁给的。 */
class RemoteListing(val entries: List<RemoteEntry>, val origin: FileOrigin)

/** 连上的不是给出这些内容的那台服务器；什么都没有发出去。 */
class OtherServerException(message: String) : java.io.IOException(message)

/** 续传判定用的远端文件身份。 */
data class RemoteStat(val size: Long, val mtime: Long, val isDir: Boolean)
