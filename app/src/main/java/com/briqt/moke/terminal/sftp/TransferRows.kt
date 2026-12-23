package com.briqt.moke.terminal.sftp

import com.briqt.moke.core.uniffi.CheckpointState
import com.briqt.moke.core.uniffi.HostKeys
import com.briqt.moke.core.uniffi.TransferLeftover
import com.briqt.moke.core.uniffi.TransferProblem
import com.briqt.moke.core.uniffi.TransferRow

internal fun TransferTask.row(target: UploadDestination? = destination, server: HostKeys?, folder: String? = null) = TransferRow(
    id, hostId, hostLabel, direction == TransferDirection.UPLOAD, remotePath, name, localUri, treeUri, actualTreeUri,
    total.knownLength(), done, CheckpointState.valueOf(state.name),
    error.takeIf { it.isNotEmpty() }?.let { TransferProblem.Text(it) }, remoteSize.knownLength(), remoteMtime.knownLength(),
    sourceVerified, remoteUid, remoteGid, appendSupported, createdAt, target?.toCore(), server, folder, null, null,
)

internal fun TransferRow.task(strings: TransferStrings, leftover: TransferLeftover? = null) = TransferTask(
    id, host, label, if (upload) TransferDirection.UPLOAD else TransferDirection.DOWNLOAD, path, name,
    uri, tree, total ?: -1L, done, TransferState.valueOf(state.name),
    error.message(strings),
    size ?: -1L, modified ?: -1L, verified == true, uid, gid, restart?.toLong(), append, created,
    if (upload) null else destination?.let { UploadDestination.fromCore(it) }, actualTree, leftover,
)

internal fun TransferProblem?.message(strings: TransferStrings): String = when (val issue = this) {
    null -> ""
    is TransferProblem.Text -> issue.v1
    is TransferProblem.Result -> strings.transferFailure(issue.v1)
    TransferProblem.Interrupted -> strings.interrupted()
    TransferProblem.OtherServer -> strings.otherServer()
    TransferProblem.OtherFolder -> strings.otherFolder()
    is TransferProblem.Destination -> when {
        issue.upload && issue.missing -> strings.destinationUnverified()
        issue.upload -> strings.destinationChanged()
        issue.missing -> strings.downloadDestinationUnverified()
        else -> strings.downloadDestinationChanged()
    }
}
