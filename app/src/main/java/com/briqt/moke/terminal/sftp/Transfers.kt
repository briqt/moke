package com.briqt.moke.terminal.sftp

import android.net.Uri
import com.briqt.moke.core.uniffi.HostKeys
import com.briqt.moke.core.uniffi.TransferDiscard
import com.briqt.moke.data.HostSummary
import com.briqt.moke.data.Route
import kotlinx.coroutines.flow.Flow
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
    /** Commands on their way that may start a task. Whoever sent one may be gone before it ends. */
    val starting: StateFlow<Int>
    /** Networks that file work in the kernel uses now, attachments included. A task's own destination may be out of date. */
    val networks: StateFlow<Set<String>>
    val storage: StateFlow<TransferStorage>
    val uploadCompletions: Flow<UploadCompletion>
    /** To [server] only, and there only while [remoteDir] leads to [folder], if that is known, however long the upload waits. */
    suspend fun enqueueUpload(
        host: HostSummary, uris: List<Uri>, remoteDir: String,
        names: List<String>? = null, destination: UploadDestination, server: HostKeys,
        confirmed: Map<String, SftpAttributes> = emptyMap(), folder: String? = null, current: () -> Boolean = { true },
    ): EnqueueResult
    /** From the server of [entry] only. */
    suspend fun enqueueDownload(host: HostSummary, entry: RemoteEntry, treeUri: Uri?, destination: UploadDestination): EnqueueResult
    suspend fun retry(id: String, restartId: Long? = null)
    fun retryStorage()
    /** Asks for the service that keeps running tasks alive, which the system may have refused before. */
    fun ensureService()
    fun cancel(id: String)
    fun interruptActive()
    fun remove(id: String)
    /** Deletes the partial file a failed download created, then removes the task.
     * It may wait long for the provider, without delaying other commands. */
    suspend fun discard(id: String): TransferDiscard
    /** The name the local file of [task] is stored under, or null when it cannot be read. */
    suspend fun fileName(task: TransferTask): String?
    fun clearFinished()
}

/** Whether there is something to keep alive. A command counts until the tasks show what it started, so it is read first. */
internal val Transfers.busy: Boolean get() = starting.value > 0 || tasks.value.any { it.active }
