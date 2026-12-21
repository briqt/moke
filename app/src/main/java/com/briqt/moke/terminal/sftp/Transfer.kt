package com.briqt.moke.terminal.sftp

import com.briqt.moke.core.uniffi.TransferLeftover
import com.briqt.moke.core.uniffi.TransferSource
import java.util.UUID

enum class TransferDirection { UPLOAD, DOWNLOAD }

enum class TransferState {
    /** 排队中，还没开始。 */
    QUEUED,
    RUNNING,
    DONE,
    /** 用户主动取消。已传的部分保留，可再「继续」。 */
    CANCELLED,
    /** 出错或被系统打断（进程被杀）。可「继续」，能续就续、不能续就重来。 */
    FAILED,
}

/**
 * 一条传输任务。**要能在进程被杀之后接着传**，所以它必须是可持久化的纯数据：
 * 断点信息（[done]）与远端身份（[remoteSize]/[remoteMtime]）都在这里，重启后据此判断能不能续。
 */
data class TransferTask(
    val id: String = UUID.randomUUID().toString(),
    val hostId: String,
    val hostLabel: String,
    val direction: TransferDirection,
    /** 远端文件完整路径。 */
    val remotePath: String,
    /** 展示名（= 文件名）。 */
    val name: String,
    /** 本地文件 URI：上传=来源；下载=已创建的目标文档（创建前为空）。 */
    val localUri: String = "",
    /** 下载目标所在的目录树 URI（用于第一次创建目标文档）。 */
    val treeUri: String = "",
    /** 总字节数；-1=未知。 */
    val total: Long = -1,
    /** 已完成字节数（续传起点）。 */
    val done: Long = 0,
    val state: TransferState = TransferState.QUEUED,
    /** 失败原因（用户可读）。 */
    val error: String = "",
    /** 上次看到的远端大小/修改时间：续传前用来判断远端文件是否还是同一个。 */
    val remoteSize: Long = -1,
    val remoteMtime: Long = -1,
    /** Only snapshots taken on an opened source are eligible for resume. */
    val sourceVerified: Boolean = false,
    val remoteUid: UInt? = null,
    val remoteGid: UInt? = null,
    /** A one-use restart request, never persisted. */
    val restartId: Long? = null,
    val appendSupported: Boolean = true,
    val createdAt: Long = 0L,
    val destination: UploadDestination? = null,
    /** Empty for system downloads. Keep the original choice for a confirmed restart. */
    val actualTreeUri: String? = null,
    /** What removing this task does with its local file; null when there is none. Never persisted. */
    val leftover: TransferLeftover? = null,
) {
    val finished: Boolean get() = state == TransferState.DONE
    val active: Boolean get() = state == TransferState.QUEUED || state == TransferState.RUNNING
    /** 0f~1f；总量未知时返回 null（UI 显示不确定进度）。 */
    val fraction: Float? get() = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else null
}

internal fun Long.knownLength(): Long? = takeIf { it >= 0 }

internal fun TransferTask.downloadSource(): TransferSource? = if (!sourceVerified) null else
    TransferSource(remotePath, remoteSize.knownLength(), remoteMtime.knownLength(), remoteUid, remoteGid)
