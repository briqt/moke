package com.briqt.moke.terminal.sftp

import android.net.Uri
import com.briqt.moke.data.HostSummary
import com.briqt.moke.data.Route
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

internal sealed interface EnqueueResult {
    data object Added : EnqueueResult
    data object InvalidNames : EnqueueResult
    data object TargetChanged : EnqueueResult
    data class Refused(val route: Route) : EnqueueResult
}

data class UploadCompletion(val hostId: String, val remoteDir: String)

internal interface Transfers {
    val onTreeUnusable: () -> Unit
    val tasks: StateFlow<List<TransferTask>>
    val storage: StateFlow<TransferStorage>
    val uploadCompletions: SharedFlow<UploadCompletion>
    suspend fun enqueueUpload(
        host: HostSummary, uris: List<Uri>, remoteDir: String,
        names: List<String>? = null, destination: UploadDestination,
        confirmed: Map<String, SftpAttributes> = emptyMap(), current: () -> Boolean = { true },
    ): EnqueueResult
    suspend fun enqueueDownload(host: HostSummary, entry: RemoteEntry, treeUri: Uri?, destination: UploadDestination): EnqueueResult
    suspend fun retry(id: String, restartId: Long? = null)
    fun retryStorage()
    fun cancel(id: String)
    fun interruptActive()
    fun remove(id: String)
    fun clearFinished()
}

internal class ManagedTransfers(private val queue: TransferManager) : Transfers {
    override val onTreeUnusable get() = queue.onTreeUnusable
    override val tasks get() = queue.tasks
    override val storage get() = queue.storage
    override val uploadCompletions get() = queue.uploadCompletions
    override suspend fun enqueueUpload(
        host: HostSummary, uris: List<Uri>, remoteDir: String, names: List<String>?, destination: UploadDestination,
        confirmed: Map<String, SftpAttributes>, current: () -> Boolean,
    ) = queue.enqueueUpload(host, uris, remoteDir, names, destination, confirmed, current)
    override suspend fun enqueueDownload(host: HostSummary, entry: RemoteEntry, treeUri: Uri?, destination: UploadDestination) =
        queue.enqueueDownload(host, entry, treeUri, destination)
    override suspend fun retry(id: String, restartId: Long?) = queue.retry(id, restartId)
    override fun retryStorage() = queue.retryStorage()
    override fun cancel(id: String) = queue.cancel(id)
    override fun interruptActive() = queue.interruptActive()
    override fun remove(id: String) = queue.remove(id)
    override fun clearFinished() = queue.clearFinished()
}
