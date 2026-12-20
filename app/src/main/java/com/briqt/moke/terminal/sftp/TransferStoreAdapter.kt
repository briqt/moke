package com.briqt.moke.terminal.sftp

import com.briqt.moke.core.uniffi.CheckpointState
import com.briqt.moke.core.uniffi.HostAnswer
import com.briqt.moke.core.uniffi.TransferCall
import com.briqt.moke.core.uniffi.TransferProblem
import com.briqt.moke.core.uniffi.TransferRow
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal fun TransferTask.row(target: UploadDestination? = destination) = TransferRow(
    id, hostId, hostLabel, direction == TransferDirection.UPLOAD, remotePath, name, localUri, treeUri,
    total.knownLength(), done, CheckpointState.valueOf(state.name),
    error.takeIf { it.isNotEmpty() }?.let { TransferProblem.Text(it) }, remoteSize.knownLength(), remoteMtime.knownLength(),
    sourceVerified, remoteUid, remoteGid, appendSupported, createdAt, target?.toCore(), null,
)

internal fun TransferRow.task(strings: TransferManager.Strings) = TransferTask(
    id, host, label, if (upload) TransferDirection.UPLOAD else TransferDirection.DOWNLOAD, path, name,
    uri, tree, total ?: -1L, done, TransferState.valueOf(state.name),
    when (val issue = error) {
        null -> ""
        is TransferProblem.Text -> issue.v1
        is TransferProblem.Result -> strings.transferFailure(issue.v1)
        TransferProblem.Interrupted -> strings.interrupted()
        is TransferProblem.Destination -> when {
            issue.upload && issue.missing -> strings.destinationUnverified()
            issue.upload -> strings.destinationChanged()
            issue.missing -> strings.downloadDestinationUnverified()
            else -> strings.downloadDestinationChanged()
        }
    },
    size ?: -1L, modified ?: -1L, verified, uid, gid, restart?.toLong(), append, created,
    if (upload) null else destination?.let { UploadDestination.fromCore(it) },
)

/** The durable write and the next run's first read always take the same lock. */
internal class TransferStoreAdapter(
    private val store: TransferManager.BackingStore,
    private val strings: TransferManager.Strings,
    private val beforeLock: suspend (TransferCall) -> Unit = {},
) {
    private val mutex = Mutex()
    private var active = 0uL
    private var written = 0uL
    private var restored = false
    private var sealed = false

    suspend fun answer(call: TransferCall): HostAnswer {
        beforeLock(call)
        return mutex.withLock {
            try {
                when (call) {
                    is TransferCall.Restore -> {
                        if (call.run < active) return@withLock HostAnswer.Failed
                        if (call.run > active) {
                            active = call.run
                            written = 0u
                            restored = false
                            sealed = false
                        }
                        if (sealed || written != 0uL) return@withLock HostAnswer.Failed
                        val (rows, notice) = store.load()
                        val result = HostAnswer.Restored(rows.map { it.row() }, notice?.discarded?.toULong(),
                            notice != null && notice.discarded == null)
                        restored = true
                        result
                    }
                    is TransferCall.Checkpoint -> {
                        if (call.run != active || !restored || sealed) return@withLock HostAnswer.Failed
                        if (call.seq > written) {
                            store.save(call.rows.map { it.task(strings) })
                            written = call.seq
                        }
                        HostAnswer.Done
                    }
                    else -> HostAnswer.Failed
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (call is TransferCall.Checkpoint) HostAnswer.WriteFailed(failure is IOException) else HostAnswer.Failed
            }
        }
    }

    suspend fun seal() = mutex.withLock { sealed = true }
}
