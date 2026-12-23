package com.briqt.moke.terminal.sftp

import android.net.Uri
import com.briqt.moke.MokeApplication
import com.briqt.moke.core.uniffi.*
import com.briqt.moke.data.HostSummary
import com.briqt.moke.data.Route
import com.briqt.moke.terminal.FileRequests
import com.briqt.moke.terminal.MokeTransferService
import com.briqt.moke.terminal.attach.Attachments
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.channels.onFailure
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** A single command stream. Before acknowledging a command, publish its snapshot
 * or a later one, even when the observer is behind the command worker. A detached
 * command starts in order, then lets later ones pass while it waits. */
internal class TransferCommands(
    private val strings: TransferStrings,
    private val onStarting: () -> Unit = {},
) {
    private class Message(
        val call: suspend (TransferQueueInterface) -> Unit, val done: CompletableDeferred<Unit>?, val detached: Boolean = false,
    )
    private val messages = Channel<Message>(Channel.UNLIMITED)
    private val projection = Mutex()
    private var revision: ULong? = null
    @Volatile private var completed = 0uL
    private var recovery: TransferRecovery? = null
    private val rows = MutableStateFlow<List<TransferTask>>(emptyList())
    val tasks = rows.asStateFlow()
    private val routes = MutableStateFlow<Set<String>>(emptySet())
    val networks = routes.asStateFlow()
    private val store = MutableStateFlow<TransferStorage>(TransferStorage.Loading)
    val storage = store.asStateFlow()
    private val pending = MutableStateFlow(0)
    val starting = pending.asStateFlow()
    // One replay slot bridges the interval between sampling the sequence
    // and subscribing. Each collector detects losses at its own consumption rate.
    private val events = MutableSharedFlow<TransferCompletion>(
        replay = 1, extraBufferCapacity = 63, onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val completions = flow {
        var consumed = completed
        events.collect { event ->
            if (event.sequence <= consumed) return@collect
            val gap = event.sequence != consumed + 1uL
            consumed = event.sequence
            emit(if (gap) UploadCompletion("", "") else UploadCompletion(event.host, event.directory))
        }
    }

    /** One that [starts] tasks counts as [starting] until it is answered, whether or not the caller still waits. */
    suspend fun call(detached: Boolean = false, starts: Boolean = false, command: suspend (TransferQueueInterface) -> Unit) {
        val answer = CompletableDeferred<Unit>()
        if (starts) {
            pending.update { it + 1 }
            answer.invokeOnCompletion { pending.update { it - 1 } }
        }
        messages.trySend(Message(command, answer, detached))
            .onFailure { answer.completeExceptionally(it ?: ClosedSendChannelException("Transfers ended")) }
        if (starts) onStarting()
        answer.await()
    }

    fun post(command: TransferCommand) {
        messages.trySend(Message({ it.command(command) }, null))
    }

    fun close() { messages.close() }

    internal suspend fun publish(next: TransferUpdate) = projection.withLock {
        if (revision?.let { it >= next.revision } == true) return@withLock
        // First, so that whoever sees a row change also sees which networks are in use since.
        routes.value = next.networks.toSet()
        rows.value = next.rows.map { it.task(strings, next.leftovers[it.id]) }
        if (recovery == null && (next.reset || next.discarded != null)) recovery = TransferRecovery(next.discarded?.toInt())
        store.value = when (val state = next.storage) {
            CheckpointStorage.Loading -> TransferStorage.Loading
            CheckpointStorage.ReadFailed -> TransferStorage.ReadFailed
            is CheckpointStorage.Ready -> TransferStorage.Ready(state.v1.toLong(), recovery)
            is CheckpointStorage.Pending -> TransferStorage.WritePending(state.seq.toLong(), state.io)
        }
        val fresh = next.events.filter { it.sequence > completed }
        if (next.completed - completed > fresh.size.toULong()) {
            // A missing completion requires a single refresh of the visible directory.
            events.tryEmit(TransferCompletion(next.completed, "", ""))
        } else {
            fresh.forEach { events.tryEmit(it) }
        }
        completed = next.completed
        revision = next.revision
    }

    suspend fun serve(queue: TransferQueueInterface) = coroutineScope {
        launch {
            var update = queue.snapshot()
            while (update != null) {
                publish(update)
                update = queue.after(update.revision)
            }
        }
        try {
            for (message in messages) {
                if (message.detached) launch(start = CoroutineStart.UNDISPATCHED) { run(queue, message) }
                else run(queue, message)
            }
        } finally {
            coroutineContext.cancelChildren()
        }
    }

    private suspend fun run(queue: TransferQueueInterface, message: Message) {
        try {
            message.call(queue)
            publish(checkNotNull(queue.snapshot()))
            message.done?.complete(Unit)
        } catch (failure: Throwable) {
            message.done?.completeExceptionally(failure)
            if (failure !is Exception) throw failure
            currentCoroutineContext().ensureActive()
        }
    }

    fun failed(failure: Throwable) {
        messages.close(failure)
        while (true) {
            val message = messages.tryReceive().getOrNull() ?: break
            message.done?.completeExceptionally(failure)
        }
    }
}

internal class KernelTransfers(
    private val app: MokeApplication,
    override val onTreeUnusable: () -> Unit,
    adapter: FileRequests? = null,
) : Transfers {
    private val strings = TransferMessages(app)
    private val documents = TransferDocuments(app.contentResolver, strings, onTreeUnusable = onTreeUnusable)
    private val commands = TransferCommands(strings, ::ensureService)
    override val tasks = commands.tasks
    override val starting = commands.starting
    override val networks = commands.networks
    override val storage = commands.storage
    override val uploadCompletions = commands.completions
    private val host = app.kernelHost
    private val owner = TransferOwner(TransferHost(app, documents, strings, adapter))
    private val shutdown: suspend () -> Unit = { stop() }
    private val worker = host.scope.async(start = CoroutineStart.LAZY) {
        try {
            val (root, queue) = withContext(NonCancellable) {
                host.submit(owner) { _, root -> root to startTransfers(root, TransferDocuments.systemDownloads()) }
            }
            try {
                commands.serve(queue)
            } finally {
                withContext(NonCancellable) {
                    queue.stop()
                    host.forget(root)
                    queue.close()
                }
            }
        } catch (failure: Throwable) {
            commands.failed(failure)
            throw failure
        }
    }

    init {
        check(host.stopTransfers == null)
        host.stopTransfers = shutdown
        worker.start()
    }

    suspend fun stop() {
        commands.close()
        worker.await()
        if (host.stopTransfers === shutdown) host.stopTransfers = null
    }

    private suspend fun enqueue(
        host: HostSummary, destination: UploadDestination, items: List<TransferItem>, current: () -> Boolean,
    ): EnqueueResult {
        var result: EnqueueResult = EnqueueResult.TargetChanged
        commands.call(starts = true) { queue ->
            val saved = app.fileRoute(host.id)
            val route = saved.route
            if (route !is Route.Ok) {
                result = EnqueueResult.Refused(route)
            } else if (destination.matches(route) && current()) {
                queue.enqueue(items, saved.stamp)
                result = EnqueueResult.Added
            }
        }
        return result
    }

    override suspend fun enqueueUpload(
        host: HostSummary, uris: List<Uri>, remoteDir: String, names: List<String>?, destination: UploadDestination,
        server: HostKeys, confirmed: Map<String, SftpAttributes>, folder: String?, current: () -> Boolean,
    ): EnqueueResult = withContext(Dispatchers.IO) {
        if (names != null && names.size != uris.size || uris.any { !Attachments.acceptable(app, it) }) {
            return@withContext EnqueueResult.InvalidNames
        }
        val route = app.fileRoute(host.id).route
        if (route !is Route.Ok) return@withContext EnqueueResult.Refused(route)
        if (!destination.matches(route)) return@withContext EnqueueResult.TargetChanged
        val metadata = uris.map(documents::queryNameSize)
        val checked = names ?: metadata.map { it.first }
        if (checked.any { !validUploadName(it) } || checked.distinct().size != checked.size) return@withContext EnqueueResult.InvalidNames
        if (!checked.containsAll(confirmed.keys)) return@withContext EnqueueResult.TargetChanged
        val items = uris.mapIndexed { index, uri ->
            val name = checked[index]
            val task = TransferTask(
                hostId = host.id, hostLabel = host.displayName, direction = TransferDirection.UPLOAD,
                remotePath = RemotePath.join(remoteDir, name), name = name, localUri = uri.toString(),
                total = metadata[index].second, createdAt = System.currentTimeMillis(),
            )
            TransferItem(task.row(destination, server, folder), confirmed[name]?.wire())
        }
        enqueue(host, destination, items, current)
    }

    override suspend fun enqueueDownload(
        host: HostSummary, entry: RemoteEntry, treeUri: Uri?, destination: UploadDestination,
    ): EnqueueResult {
        val size = if (entry.isLink) -1L else entry.size
        val task = TransferTask(
            hostId = host.id, hostLabel = host.displayName, direction = TransferDirection.DOWNLOAD,
            destination = destination, remotePath = entry.path, name = entry.name, treeUri = treeUri?.toString().orEmpty(),
            total = size, remoteSize = size, remoteMtime = if (entry.isLink) -1L else entry.mtime,
            createdAt = System.currentTimeMillis(),
        )
        return enqueue(host, destination, listOf(TransferItem(task.row(destination, checkNotNull(entry.origin).server), null))) { true }
    }

    override suspend fun retry(id: String, restartId: Long?) = commands.call(starts = true) { queue ->
        val task = queue.snapshot()?.rows?.firstOrNull { it.id == id } ?: return@call
        val saved = app.fileRoute(task.host)
        queue.retry(id, restartId?.toULong(), saved.stamp)
    }
    override suspend fun discard(id: String): TransferDiscard {
        var outcome = TransferDiscard.UNCHANGED
        commands.call(detached = true) { queue -> outcome = queue.discard(id) }
        return outcome
    }
    override suspend fun fileName(task: TransferTask): String? = withContext(Dispatchers.IO) {
        documents.displayName(Uri.parse(task.localUri))
    }
    override fun cancel(id: String) = commands.post(TransferCommand.Cancel(id))
    override fun interruptActive() = commands.post(TransferCommand.Interrupt)
    override fun remove(id: String) = commands.post(TransferCommand.Remove(id))
    override fun clearFinished() = commands.post(TransferCommand.Clear)
    override fun retryStorage() = commands.post(TransferCommand.RetryStorage)
    override fun ensureService() { if (busy) MokeTransferService.start(app) }
}
