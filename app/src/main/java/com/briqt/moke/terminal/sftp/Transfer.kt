package com.briqt.moke.terminal.sftp

import com.briqt.moke.core.uniffi.TransferSource
import org.json.JSONObject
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
) {
    val finished: Boolean get() = state == TransferState.DONE
    val active: Boolean get() = state == TransferState.QUEUED || state == TransferState.RUNNING
    /** 0f~1f；总量未知时返回 null（UI 显示不确定进度）。 */
    val fraction: Float? get() = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else null

    fun toJson(): JSONObject = JSONObject().apply {
        destination?.takeIf { it.persistable }?.let { put("destination", it.toJson()) }
        put("id", id)
        put("hostId", hostId)
        put("hostLabel", hostLabel)
        put("direction", direction.name)
        put("remotePath", remotePath)
        put("name", name)
        put("localUri", localUri)
        put("treeUri", treeUri)
        actualTreeUri?.let { put("actualTreeUri", it) }
        put("total", total)
        put("done", done)
        put("state", state.name)
        put("error", error)
        put("remoteSize", remoteSize)
        put("remoteMtime", remoteMtime)
        put("sourceVerified", sourceVerified)
        remoteUid?.let { put("remoteUid", it.toLong()) }
        remoteGid?.let { put("remoteGid", it.toLong()) }
        put("appendSupported", appendSupported)
        put("createdAt", createdAt)
    }

    companion object {
        fun fromJson(o: JSONObject) = TransferTask(
            destination = o.optJSONObject("destination")?.let(UploadDestination::fromJson)?.takeIf { it.persistable },
            id = o.optString("id", UUID.randomUUID().toString()),
            hostId = o.optString("hostId", ""),
            hostLabel = o.optString("hostLabel", ""),
            direction = runCatching { TransferDirection.valueOf(o.optString("direction", "DOWNLOAD")) }
                .getOrDefault(TransferDirection.DOWNLOAD),
            remotePath = o.optString("remotePath", ""),
            name = o.optString("name", ""),
            localUri = o.optString("localUri", ""),
            treeUri = o.optString("treeUri", ""),
            actualTreeUri = o.opt("actualTreeUri") as? String,
            total = o.optLong("total", -1),
            done = o.optLong("done", 0),
            state = runCatching { TransferState.valueOf(o.optString("state", "QUEUED")) }
                .getOrDefault(TransferState.QUEUED),
            error = o.optString("error", ""),
            remoteSize = o.optLong("remoteSize", -1),
            remoteMtime = o.optLong("remoteMtime", -1),
            sourceVerified = o.optBoolean("sourceVerified", false),
            remoteUid = if (o.has("remoteUid")) o.get("remoteUid").toString().toUInt() else null,
            remoteGid = if (o.has("remoteGid")) o.get("remoteGid").toString().toUInt() else null,
            appendSupported = o.optBoolean("appendSupported", true),
            createdAt = o.optLong("createdAt", 0L),
        )
    }
}

internal fun Long.knownLength(): Long? = takeIf { it >= 0 }

internal fun TransferTask.downloadSource(): TransferSource? = if (!sourceVerified) null else
    TransferSource(remotePath, remoteSize.knownLength(), remoteMtime.knownLength(), remoteUid, remoteGid)
