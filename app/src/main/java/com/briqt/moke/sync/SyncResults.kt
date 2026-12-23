package com.briqt.moke.sync

import com.briqt.moke.core.uniffi.RestoreOverall
import com.briqt.moke.core.uniffi.RestoreStep
import com.briqt.moke.core.uniffi.summarizeRestore
import com.briqt.moke.data.NetworkSummary
import java.time.ZoneId

enum class RestoreCategory { HOSTS, KEYS, NETWORKS, FINGERPRINTS, SETTINGS }
enum class RestoreMode { MERGE, REPLACE }

/** 一个远端备份：文件信息 + 从文件名解析出的元数据。 */
data class RemoteBackup(val file: RemoteFile, val parsed: BackupName.Parsed?) {
    val name: String get() = file.name

    /** 列表排序：文件名里的时间优先，解析不了的用服务器修改时间。 */
    val sortKey: Long get() = parsed?.time?.atZone(ZoneId.systemDefault())?.toInstant()?.toEpochMilli() ?: file.modifiedMillis ?: 0L
}

sealed interface SyncError {
    data class WebDav(val failure: WebDavFailure, val status: Int = 0) : SyncError
    /** 本机主机、密钥或网络库解不开 / 还没读到。 */
    data object LocalUnreadable : SyncError
    data object NotConfigured : SyncError
    data object Unavailable : SyncError
    data object Storage : SyncError
    /** The settings were handed over to be stored, and nothing came back. */
    data object Unconfirmed : SyncError
}

sealed interface SyncOutcome<out T> {
    data class Ok<T>(val value: T) : SyncOutcome<T>
    data class Failed(val error: SyncError) : SyncOutcome<Nothing>

    /** The server may have done what was asked all the same. */
    val unanswered get() = ((this as? Failed)?.error as? SyncError.WebDav)?.failure == WebDavFailure.NETWORK
}

/** Why a restore step did not complete. */
enum class StepReason {
    /** The local data changed after the preview. */
    STALE,
    /** A network or key the step relies on is not what the plan assumed. */
    DEPENDENCY,
    /** The tailnet limit was reached. */
    CAPACITY,
    /** Signing out or removing a network failed; that network was kept. */
    CLEANUP,
    /** Host records were written but the group layout was not. */
    LAYOUT,
}

/** What one restore category actually did. */
sealed interface StepOutcome {
    data object Committed : StepOutcome
    data object Unchanged : StepOutcome
    data class Partial(val reason: StepReason) : StepOutcome
    data class Skipped(val reason: StepReason) : StepOutcome
    data object NotStarted : StepOutcome
    data object Failed : StepOutcome
}

data class ApplyResult(
    val outcomes: Map<RestoreCategory, StepOutcome>,
    /** 恢复后需要在本机登录的 tailnet。 */
    val needsLogin: List<NetworkSummary>,
    val languageChanged: Boolean,
    val abortedAt: String? = null,
    /** Networks whose sign-in on this device is gone, if the list may still name them ([networkListCommitConfirmed] is false). */
    val clearedNames: List<String> = emptyList(),
    val clearedIdentities: List<String> = emptyList(),
    val networkListCommitConfirmed: Boolean? = null,
) {
    /** Categories that did not fully complete. */
    val failed: Set<RestoreCategory> get() =
        outcomes.filterValues { it != StepOutcome.Committed && it != StepOutcome.Unchanged }.keys

    val overall: RestoreOverall get() = summarizeRestore(outcomes.values.map {
        when (it) {
            StepOutcome.Committed -> RestoreStep.COMMITTED
            StepOutcome.Unchanged -> RestoreStep.UNCHANGED
            is StepOutcome.Partial -> RestoreStep.PARTIAL
            StepOutcome.NotStarted, is StepOutcome.Skipped -> RestoreStep.SKIPPED
            StepOutcome.Failed -> RestoreStep.FAILED
        }
    })

    val stale: Boolean get() = outcomes.values.any { (it as? StepOutcome.Skipped)?.reason == StepReason.STALE ||
        (it as? StepOutcome.Partial)?.reason == StepReason.STALE }
}
