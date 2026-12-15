package com.briqt.moke.terminal.sftp

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.TransferEffect
import com.briqt.moke.core.uniffi.TransferResult
import com.briqt.moke.data.HostSummary
import com.briqt.moke.data.HostStore
import com.briqt.moke.data.KeyStore
import com.briqt.moke.data.MissingKind
import com.briqt.moke.data.NetworkStore
import com.briqt.moke.data.Route
import com.briqt.moke.data.summaries
import com.briqt.moke.data.resolveRouteSummaries
import com.briqt.moke.localized
import com.briqt.moke.net.connectFailureText
import com.briqt.moke.net.refusalText
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class AttemptAbort {
    CANCELLED,
    INTERRUPTED,
}

internal class TransferAttempt(
    val taskId: String,
    val attemptId: Long,
) {
    // All mutable fields are guarded by the queue state lock.
    var abortReason: AttemptAbort? = null
    var confirmedOffset: Long? = null
    var lastProgressAt = 0L
    val resources = mutableSetOf<AutoCloseable>()
}

internal sealed interface EnqueueResult {
    data object Added : EnqueueResult
    data object InvalidNames : EnqueueResult
    data object TargetChanged : EnqueueResult
    data class Refused(val route: Route) : EnqueueResult
}

data class UploadCompletion(val hostId: String, val remoteDir: String)

/**
 * 传输队列：**串行**执行，一次一个文件。
 *
 * 生存期与 app 进程一致（挂在 Application 上），配合 [com.briqt.moke.terminal.MokeTransferService]
 * 的前台通知在退后台/关屏时继续传。任务表持久化在 [TransferStore]：进程被杀后重进应用，
 * 中断的任务会以「已中断」出现。下载可继续；上传目标/覆盖授权仅留内存，重启后须从文件页重新选择，
 * 不能按可能已更改的主机配置续写未知目标。
 */
class TransferManager internal constructor(
    private val appContext: Context?,
    private val scope: CoroutineScope,
    private val backingStore: BackingStore,
    private val routeResolver: suspend (String) -> Route,
    private val strings: Strings,
    internal val onTreeUnusable: () -> Unit = {},
    private val customExecutor: AttemptExecutor? = null,
) {

    constructor(
        context: Context, hostStore: HostStore, networkStore: NetworkStore, keyStore: KeyStore,
        onTreeUnusable: () -> Unit = {},
    ) : this(
        appContext = context.applicationContext,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        backingStore = StoreAdapter(TransferStore(context.applicationContext)),
        routeResolver = { hostId ->
            resolveRouteSummaries(hostId, hostStore.summaries.first(), networkStore.summaries.first(), keyStore.summaries.first())
        },
        strings = ContextStrings(context.applicationContext),
        onTreeUnusable = onTreeUnusable,
    )

    internal interface BackingStore {
        suspend fun load(): List<TransferTask>
        suspend fun save(list: List<TransferTask>)
    }

    internal interface Strings {
        fun interrupted(): String
        fun hostGone(): String
        fun routeRefusal(route: Route): String
        fun destinationUnverified(): String
        fun downloadDestinationChanged(): String
        fun downloadDestinationUnverified(): String
        fun destinationChanged(): String
        fun remoteChanged(): String
        fun remoteMissing(): String
        fun localUnwritable(): String
        fun overwriteRequired(): String
        fun localUnreadable(): String
        fun localSeekFailed(): String
        fun createFailed(): String
        fun transferFailure(result: TransferResult): String = overwriteRequired()
        fun describeFailure(t: Throwable, notice: String?): String
    }

    internal interface AttemptCallbacks {
        val isAborted: Boolean
        fun attachCloseable(resource: AutoCloseable, abortAsync: (AutoCloseable) -> Unit)
        fun detachCloseable(resource: AutoCloseable): Boolean
        fun updateTask(transform: (TransferTask) -> TransferTask)
        fun reportProgress(done: Long)
        fun currentTask(): TransferTask?
    }

    internal fun interface AttemptExecutor {
        suspend fun execute(
            task: TransferTask,
            route: Route.Ok,
            allowOverwrite: Boolean,
            callbacks: AttemptCallbacks,
        ): Pair<Long, String?>
    }

    private class StoreAdapter(private val delegate: TransferStore) : BackingStore {
        override suspend fun load(): List<TransferTask> = delegate.load()
        override suspend fun save(list: List<TransferTask>) = delegate.save(list)
    }

    private class ContextStrings(private val context: Context) : Strings {
        override fun interrupted(): String = context.localized(R.string.transfer_interrupted)
        override fun hostGone(): String = context.localized(R.string.transfer_host_gone)
        override fun routeRefusal(route: Route): String = route.refusalText(context).orEmpty()
        override fun destinationUnverified(): String = context.localized(R.string.transfer_destination_unverified)
        override fun downloadDestinationChanged(): String = context.localized(R.string.transfer_download_destination_changed)
        override fun downloadDestinationUnverified(): String = context.localized(R.string.transfer_download_destination_unverified)
        override fun destinationChanged(): String = context.localized(R.string.transfer_destination_changed)
        override fun remoteChanged(): String = context.localized(R.string.viewer_conflict_title)
        override fun remoteMissing(): String = context.localized(R.string.transfer_remote_missing)
        override fun localUnwritable(): String = context.localized(R.string.transfer_local_unwritable)
        override fun overwriteRequired(): String = context.localized(R.string.transfer_overwrite_required)
        override fun localUnreadable(): String = context.localized(R.string.transfer_local_unreadable)
        override fun localSeekFailed(): String = context.localized(R.string.transfer_local_seek_failed)
        override fun createFailed(): String = context.localized(R.string.transfer_create_failed)
        override fun transferFailure(result: TransferResult): String = when (result) {
            is TransferResult.LengthMismatch -> context.localized(R.string.transfer_length_mismatch, result.expected, result.actual)
            TransferResult.NeedsConfirmation -> context.localized(R.string.transfer_check_failed)
            TransferResult.Changed -> remoteChanged()
            is TransferResult.Failed -> context.localized(when (result.effect) {
                TransferEffect.UNKNOWN -> R.string.transfer_unknown
                TransferEffect.POSSIBLY_PARTIAL -> R.string.transfer_partial
                TransferEffect.UNTOUCHED -> R.string.transfer_unverified
            })
            else -> context.localized(R.string.transfer_unverified)
        }
        override fun describeFailure(t: Throwable, notice: String?): String {
            val base = t.connectFailureText(context).takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
            return if (notice.isNullOrBlank()) base else "$notice\n$base"
        }
    }

    private val resolver: ContentResolver
        get() = checkNotNull(appContext) { "ContentResolver requires Android Context" }.contentResolver

    private val _tasks = MutableStateFlow<List<TransferTask>>(emptyList())
    val tasks: StateFlow<List<TransferTask>> = _tasks.asStateFlow()

    /**
     * Protects in-memory state transitions of [_tasks], [generations], and [activeAttempts]
     * without side effects inside CAS lambdas. Lock order: `pumpLock` -> `stateLock`; never perform I/O inside either.
     */
    private val stateLock = Any()
    private var mutationSeq = 0L
    private val persistWakeup = Channel<Unit>(Channel.CONFLATED)
    private val generations = HashMap<String, Long>()
    private val activeAttempts = HashMap<String, TransferAttempt>()

    private var pump: Job? = null
    private val pumpLock = Any()
    // A restored task has no implicit overwrite permission. Existing task JSON stays unchanged.
    private val uploadPermissions = ConcurrentHashMap<String, UploadPermission>()

    private data class ClaimedAttempt(val task: TransferTask, val attempt: TransferAttempt)

    private val _storage = MutableStateFlow<TransferStorage>(TransferStorage.Loading)
    val storage: StateFlow<TransferStorage> = _storage.asStateFlow()
    private val retryWakeup = Channel<Unit>(Channel.CONFLATED)

    fun retryStorage() {
        if (storage.value is TransferStorage.ReadFailed || storage.value is TransferStorage.WritePending) {
            retryWakeup.trySend(Unit)
        }
    }

    init {
        scope.launch { maintainCheckpoints() }
    }

    /** One reader/writer owns the persisted sequence. Never write until the first successful read. */
    private suspend fun maintainCheckpoints() {
        while (true) {
            _storage.value = TransferStorage.Loading
            try {
                val loaded = backingStore.load()
                val restored = restorePersistedTransfers(loaded, strings.interrupted())
                synchronized(stateLock) {
                    val existingIds = _tasks.value.mapTo(HashSet()) { it.id }
                    val older = restored.filterNot { it.id in existingIds }
                    older.forEach { generations[it.id] = 1L }
                    _tasks.value = older + _tasks.value
                    _storage.value = TransferStorage.Ready(0)
                    if (restored != loaded || older.size != restored.size) persist()
                }
                break
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _storage.value = TransferStorage.ReadFailed
                retryWakeup.receive()
            }
        }
        var savedSeq = 0L
        var backoff = 500L
        for (signal in persistWakeup) {
            while (true) {
                val (seq, snapshot) = synchronized(stateLock) {
                    mutationSeq to _tasks.value.map { task ->
                        val offset = activeAttempts[task.id]?.confirmedOffset
                        if (offset != null) task.copy(done = offset) else task
                    }
                }
                if (seq == savedSeq) break
                try {
                    backingStore.save(snapshot)
                    savedSeq = seq
                    _storage.value = TransferStorage.Ready(seq)
                    backoff = 500L
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _storage.value = TransferStorage.WritePending(seq, e is java.io.IOException)
                    kotlinx.coroutines.withTimeoutOrNull(backoff) { retryWakeup.receive() }
                    backoff = minOf(backoff * 2, 30_000L)
                }
            }
        }
    }

    // ---------- 入队 ----------

    /** 上传本地文档（SAF URI）到远端目录。 */
    internal suspend fun enqueueUpload(
        host: HostSummary, uris: List<Uri>, remoteDir: String,
        names: List<String>? = null, destination: UploadDestination,
        confirmed: Map<String, SftpAttributes> = emptyMap(),
        current: () -> Boolean = { true },
    ): EnqueueResult = withContext(Dispatchers.IO) {
        if (names != null && names.size != uris.size) return@withContext EnqueueResult.InvalidNames
        enqueueRefusal(host.id, destination)?.let { return@withContext it }
        val metadata = uris.map { queryNameSize(it) }
        val checkedNames = names ?: metadata.map { it.first }
        if (checkedNames.any { !validUploadName(it) } || checkedNames.distinct().size != checkedNames.size) return@withContext EnqueueResult.InvalidNames
        // Content providers may suspend the request while the destination is edited.
        enqueueRefusal(host.id, destination)?.let { return@withContext it }
        if (!current() || !checkedNames.containsAll(confirmed.keys)) return@withContext EnqueueResult.TargetChanged
        val added = uris.mapIndexed { index, uri ->
            val name = checkedNames[index]
            TransferTask(
                hostId = host.id,
                hostLabel = host.displayName,
                direction = TransferDirection.UPLOAD,
                remotePath = RemotePath.join(remoteDir, name),
                name = name,
                localUri = uri.toString(),
                total = metadata[index].second,
                createdAt = System.currentTimeMillis(),
            ).also { uploadPermissions[it.id] = UploadPermission(destination, confirmed[name]) }
        }
        addAll(added)
        EnqueueResult.Added
    }

    /**
     * 下载远端文件。[treeUri] 为空表示用默认落点（系统「下载」下的 `Moke` 子目录），
     * 非空则落到用户自己选的目录树。目标文档在真正开始传时才创建。
     */
    private suspend fun enqueueRefusal(hostId: String, destination: UploadDestination): EnqueueResult? {
        val route = routeResolver(hostId)
        return when {
            route !is Route.Ok -> EnqueueResult.Refused(route)
            !destination.matches(route) -> EnqueueResult.TargetChanged
            else -> null
        }
    }

    internal suspend fun enqueueDownload(host: HostSummary, entry: RemoteEntry, treeUri: Uri?, destination: UploadDestination): EnqueueResult {
        enqueueRefusal(host.id, destination)?.let { return it }
        addAll(
            listOf(
                TransferTask(
                    hostId = host.id,
                    hostLabel = host.displayName,
                    direction = TransferDirection.DOWNLOAD,
                    destination = destination,
                    remotePath = entry.path,
                    name = entry.name,
                    treeUri = treeUri?.toString().orEmpty(),
                    total = if (entry.isLink) -1 else entry.size,
                    remoteSize = if (entry.isLink) -1 else entry.size,
                    remoteMtime = if (entry.isLink) -1 else entry.mtime,
                    createdAt = System.currentTimeMillis(),
                )
            )
        )
        return EnqueueResult.Added
    }

    internal fun enqueueTasksForTest(list: List<TransferTask>, uploadDestination: UploadDestination? = null, allowOverwrite: Boolean = false) {
        if (uploadDestination != null) {
            list.filter { it.direction == TransferDirection.UPLOAD }.forEach {
                uploadPermissions[it.id] = UploadPermission(uploadDestination, if (allowOverwrite) SftpAttributes() else null)
            }
        }
        addAll(list)
    }

    private fun addAll(list: List<TransferTask>) {
        if (list.isEmpty()) return
        synchronized(stateLock) {
            list.forEach { generations[it.id] = 1L }
            _tasks.value = _tasks.value + list
            persist()
        }
        start()
    }

    // ---------- 控制 ----------

    private fun abortResourceOffMain(resource: AutoCloseable) {
        if (resource is SftpSession) {
            resource.abort()
        } else {
            scope.launch(Dispatchers.IO) { runCatching { resource.close() } }
        }
    }

    fun cancel(id: String) = stopActive(id, AttemptAbort.CANCELLED)

    fun interruptActive() = stopActive(null, AttemptAbort.INTERRUPTED)

    private fun stopActive(id: String?, reason: AttemptAbort) {
        val message = if (reason == AttemptAbort.INTERRUPTED) strings.interrupted() else ""
        val resources = mutableListOf<AutoCloseable>()
        synchronized(stateLock) {
            if (_tasks.value.none { it.active && (id == null || it.id == id) }) return
            _tasks.value = _tasks.value.map { task ->
                if (!task.active || (id != null && task.id != id)) return@map task
                val attempt = activeAttempts.remove(task.id)
                attempt?.let {
                    it.abortReason = reason
                    resources.addAll(it.resources)
                    it.resources.clear()
                }
                uploadPermissions[task.id]?.replacement = null
                task.copy(
                    done = attempt?.confirmedOffset ?: task.done,
                    state = if (reason == AttemptAbort.INTERRUPTED) TransferState.FAILED else TransferState.CANCELLED,
                    error = message,
                )
            }
            persist()
        }
        resources.forEach(::abortResourceOffMain)
    }

    /** Only an explicit response to the current request may discard a checkpoint. */
    fun retry(id: String, restartId: Long? = null) {
        var retired: UploadPermission? = null
        synchronized(stateLock) {
            val task = _tasks.value.firstOrNull { it.id == id } ?: return
            if (task.active || task.finished || task.restartId != restartId) return
            val next = if (restartId == null) {
                uploadPermissions[id]?.replacement = null
                task
            } else {
                if (task.direction == TransferDirection.UPLOAD) {
                    val old = uploadPermissions[id] ?: return
                    retired = old
                    uploadPermissions[id] = UploadPermission(old.destination, old.restartTarget)
                }
                task.copy(
                    done = 0, total = -1, remoteSize = -1, remoteMtime = -1, sourceVerified = false,
                    remoteUid = null, remoteGid = null, restartId = null, appendSupported = true,
                    localUri = if (task.direction == TransferDirection.DOWNLOAD) "" else task.localUri,
                )
            }
            generations[id] = (generations[id] ?: 1L) + 1L
            _tasks.value = _tasks.value.map {
                if (it.id == id) next.copy(state = TransferState.QUEUED, error = "") else it
            }
            persist()
        }
        retired?.release()
        start()
    }

    fun remove(id: String) {
        val resources = mutableListOf<AutoCloseable>()
        val permission = synchronized(stateLock) {
            generations.remove(id)
            activeAttempts.remove(id)?.let {
                it.abortReason = AttemptAbort.CANCELLED
                resources.addAll(it.resources)
                it.resources.clear()
            }
            _tasks.value = _tasks.value.filterNot { it.id == id }
            persist()
            uploadPermissions.remove(id)
        }
        resources.forEach(::abortResourceOffMain)
        permission?.release()
    }

    fun clearFinished() {
        val permissions = synchronized(stateLock) {
            val (removed, kept) = _tasks.value.partition { it.finished || it.state == TransferState.CANCELLED }
            _tasks.value = kept
            persist()
            removed.mapNotNull { generations.remove(it.id); uploadPermissions.remove(it.id) }
        }
        permissions.forEach { it.release() }
    }

    // ---------- 执行 ----------

    private fun start() {
        val next = synchronized(pumpLock) {
            if (pump != null) return
            scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) { pumpLoop() }.also { pump = it }
        }
        next.start()
    }

    private fun claimNextQueued(): ClaimedAttempt? = synchronized(stateLock) {
        val task = _tasks.value.firstOrNull { it.state == TransferState.QUEUED } ?: return@synchronized null
        val gen = generations[task.id] ?: 1L
        generations[task.id] = gen
        val attempt = TransferAttempt(task.id, gen)
        activeAttempts[task.id] = attempt
        ClaimedAttempt(task, attempt)
    }

    private suspend fun pumpLoop() {
        val self = kotlin.coroutines.coroutineContext[Job]
        try {
            while (true) {
                val claimed = synchronized(pumpLock) {
                    claimNextQueued() ?: run { pump = null; null }
                } ?: return
                runCatching { runOne(claimed.task, claimed.attempt) }.onFailure { t ->
                    // Closing one native session may cancel its call while the queue itself is still active.
                    if (t is CancellationException) currentCoroutineContext().ensureActive()
                    failAttempt(claimed.attempt, t, null)
                }
            }
        } finally {
            synchronized(pumpLock) { if (pump === self) pump = null }
        }
    }

    private fun isCurrentAttemptLocked(attempt: TransferAttempt): Boolean =
        generations[attempt.taskId] == attempt.attemptId && activeAttempts[attempt.taskId] === attempt &&
            attempt.abortReason == null && _tasks.value.any { it.id == attempt.taskId && it.active }

    private fun currentForAttempt(attempt: TransferAttempt): TransferTask? = synchronized(stateLock) {
        if (!isCurrentAttemptLocked(attempt)) null else _tasks.value.firstOrNull { it.id == attempt.taskId }
    }

    private fun updateForAttempt(attempt: TransferAttempt, transform: (TransferTask) -> TransferTask) {
        synchronized(stateLock) {
            if (!isCurrentAttemptLocked(attempt)) return
            _tasks.value = _tasks.value.map { if (it.id == attempt.taskId) transform(it) else it }
            persist()
        }
    }

    private fun markRunning(attempt: TransferAttempt): TransferTask? = synchronized(stateLock) {
        if (!isCurrentAttemptLocked(attempt)) return null
        val current = _tasks.value.firstOrNull { it.id == attempt.taskId } ?: return null
        if (current.state != TransferState.QUEUED) return null
        val running = current.copy(state = TransferState.RUNNING, error = "")
        _tasks.value = _tasks.value.map { if (it.id == attempt.taskId) running else it }
        persist()
        running
    }

    private fun failBeforeRunning(attempt: TransferAttempt, reason: String) {
        synchronized(stateLock) {
            if (!isCurrentAttemptLocked(attempt)) return
            val current = _tasks.value.firstOrNull { it.id == attempt.taskId } ?: return
            if (current.state != TransferState.QUEUED) return
            _tasks.value = _tasks.value.map {
                if (it.id == attempt.taskId) it.copy(state = TransferState.FAILED, error = reason) else it
            }
            activeAttempts.remove(attempt.taskId, attempt)
            persist()
        }
    }

    private fun finishAttempt(attempt: TransferAttempt, pos: Long) {
        var permission: UploadPermission? = null
        val task = synchronized(stateLock) {
            if (!isCurrentAttemptLocked(attempt)) return
            val current = _tasks.value.firstOrNull { it.id == attempt.taskId && it.state == TransferState.RUNNING } ?: return
            activeAttempts.remove(current.id)
            permission = uploadPermissions.remove(current.id)
            _tasks.value = _tasks.value.map {
                if (it.id == current.id) current.copy(state = TransferState.DONE, done = pos) else it
            }
            persist()
            current
        }
        permission?.release()
        if (task.direction == TransferDirection.UPLOAD) {
            _uploadCompletions.tryEmit(UploadCompletion(task.hostId, RemotePath.parent(task.remotePath)))
        }
    }

    private fun failAttempt(attempt: TransferAttempt, t: Throwable, notice: String?, restartTarget: SftpAttributes? = null) {
        val error = if (t is TransferFailure) strings.transferFailure(t.result) else strings.describeFailure(t, notice)
        synchronized(stateLock) {
            if (!isCurrentAttemptLocked(attempt)) return
            activeAttempts.remove(attempt.taskId)
            uploadPermissions[attempt.taskId]?.restartTarget = restartTarget
            _tasks.value = _tasks.value.map { task ->
                if (task.id != attempt.taskId) task else task.copy(
                    done = attempt.confirmedOffset ?: task.done,
                    state = TransferState.FAILED,
                    error = error,
                    restartId = attempt.attemptId.takeIf { t is TransferFailure && t.result == TransferResult.NeedsConfirmation },
                )
            }
            persist()
        }
    }

    private suspend fun runOne(initialTask: TransferTask, attempt: TransferAttempt) {
        try {
            // 与终端同一条路由规则：失效的跳板机或网络一律不连，绝不退回直连。
            val route = routeResolver(initialTask.hostId)
            if (route !is Route.Ok) {
                val reason = if (route == Route.Missing(MissingKind.HOST)) strings.hostGone()
                else strings.routeRefusal(route)
                failBeforeRunning(attempt, reason)
                return
            }

            if (initialTask.direction == TransferDirection.DOWNLOAD && !uploadDestinationMatches(initialTask.destination, route)) {
                val reason = if (initialTask.destination == null) strings.downloadDestinationUnverified() else strings.downloadDestinationChanged()
                failBeforeRunning(attempt, reason)
                return
            }
            val permission = uploadPermissions[initialTask.id]
            if (initialTask.direction == TransferDirection.UPLOAD && !uploadDestinationMatches(permission?.destination, route)) {
                val reason = if (permission == null) strings.destinationUnverified() else strings.destinationChanged()
                failBeforeRunning(attempt, reason)
                return
            }

            val runningTask = markRunning(attempt) ?: return
            val callbacks = object : AttemptCallbacks {
                override val isAborted: Boolean
                    get() = currentForAttempt(attempt) == null
                override fun attachCloseable(resource: AutoCloseable, abortAsync: (AutoCloseable) -> Unit) {
                    val late = synchronized(stateLock) {
                        if (isCurrentAttemptLocked(attempt)) {
                            attempt.resources.add(resource)
                            false
                        } else true
                    }
                    if (late) abortAsync(resource)
                }
                override fun detachCloseable(resource: AutoCloseable) =
                    synchronized(stateLock) { attempt.resources.remove(resource) }
                override fun updateTask(transform: (TransferTask) -> TransferTask) =
                    updateForAttempt(attempt, transform)
                override fun reportProgress(done: Long) = progress(attempt, done)
                override fun currentTask(): TransferTask? = currentForAttempt(attempt)
            }

            val replacement = synchronized(stateLock) {
                if (!isCurrentAttemptLocked(attempt)) return
                permission?.replacement.also { permission?.replacement = null }
            }
            if (customExecutor != null) {
                val (pos, _) = customExecutor.execute(runningTask, route, replacement != null, callbacks)
                // The test executor models an EOF with successful closes.
                val stream = TransferStream(0, runningTask.total.knownLength(), {}, { callbacks.isAborted })
                stream.facts.pos = pos
                stream.facts.eof = true
                finishAttempt(attempt, stream.finish())
                return
            }

            val ctx = checkNotNull(appContext) { "SftpSession requires Android Context" }
            val session = SftpSession(route.host, route.jump, ctx, route.network)
            callbacks.attachCloseable(session) { (it as SftpSession).abort() }
            try {
                val io = TransferIo(resolver, session, runningTask, callbacks) {
                    val latest = routeResolver(initialTask.hostId)
                    if (latest !is Route.Ok || !uploadDestinationMatches(permission?.destination ?: initialTask.destination, latest)) {
                        throw TransferFailure(TransferResult.Unverifiable)
                    }
                }
                val pos = when (runningTask.direction) {
                    TransferDirection.DOWNLOAD -> io.download(::createTarget)
                    TransferDirection.UPLOAD -> io.upload(checkNotNull(permission), replacement)
                }
                finishAttempt(attempt, pos)
            } catch (t: Throwable) {
                if (t is CancellationException) currentCoroutineContext().ensureActive()
                var observed: SftpAttributes? = null
                if (t is TransferFailure && t.result == TransferResult.NeedsConfirmation && !callbacks.isAborted) {
                    if (permission != null) {
                        try {
                            observed = session.inspectUpload(initialTask.remotePath)
                        } catch (e: Exception) {
                            failAttempt(attempt, TransferFailure(TransferResult.Unverifiable), null)
                            return
                        }
                    }
                }
                failAttempt(attempt, t, session.consumeNotice(), observed)
            } finally {
                if (callbacks.detachCloseable(session)) session.close()
            }
        } catch (t: Throwable) {
            if (t is CancellationException) currentCoroutineContext().ensureActive()
            failAttempt(attempt, t, null)
        }
    }

    /** 上传成功回调（hostId, 远端目录）：上层据此刷新正在看的那个目录。 */
    private val _uploadCompletions = MutableSharedFlow<UploadCompletion>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val uploadCompletions: SharedFlow<UploadCompletion> = _uploadCompletions.asSharedFlow()

    // ---------- 小工具 ----------

    /** 进度更新做节流：每 250ms 或每 1MB 才推一次，避免高频重组把 UI 拖垮。 */
    private fun progress(attempt: TransferAttempt, done: Long) {
        val now = System.currentTimeMillis()
        synchronized(stateLock) {
            if (!isCurrentAttemptLocked(attempt)) return
            val task = _tasks.value.firstOrNull { it.id == attempt.taskId && it.state == TransferState.RUNNING } ?: return
            attempt.confirmedOffset = done
            if (now - attempt.lastProgressAt < 250 && done - task.done < 1_000_000) return
            attempt.lastProgressAt = now
            _tasks.value = _tasks.value.map { if (it.id == task.id) it.copy(done = done) else it }
            persist()
        }
    }

    private fun persist() {
        synchronized(stateLock) {
            mutationSeq++
            persistWakeup.trySend(Unit)
        }
    }

    /**
     * 目标文档：用户选过目录就落那儿，否则落默认的「下载/Moke」。
     *
     * 用户选的目录可能已经不可用（被删掉、被撤授权、SD 卡拔了）。这时不能就这么失败——
     * 回落到默认落点并让上层忘掉这个目录，下次直接用默认的。
     */
    private fun createTarget(task: TransferTask): Uri {
        val tree = task.treeUri.takeIf { it.isNotBlank() } ?: return createInDownloads(task.name)
        return runCatching { createInTree(Uri.parse(tree), task.name) }.getOrElse {
            onTreeUnusable()
            createInDownloads(task.name)
        }
    }

    private fun createInTree(tree: Uri, name: String): Uri {
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        return DocumentsContract.createDocument(resolver, parent, RemotePath.guessMime(name), name)
            ?: throw IllegalStateException(strings.createFailed())
    }

    /**
     * 默认落点：系统「下载」下的 `Moke` 子目录，经 MediaStore 写入——**零存储权限、零选择器**。
     * 同名由 MediaStore 自己让位（`name (1).ext`），不覆盖。
     */
    private fun createInDownloads(name: String): Uri {
        // 先试子目录；部分系统不会为 RELATIVE_PATH 里不存在的子目录自动建文件夹，
        // 故插入后立即探一次写入：不通就删掉无效记录，退回「下载」根目录。
        insertDownload(name, "${Environment.DIRECTORY_DOWNLOADS}/$DEFAULT_SUBDIR")?.let { uri ->
            if (touchable(uri)) return uri
            runCatching { resolver.delete(uri, null, null) }
        }
        val fallback = insertDownload(name, Environment.DIRECTORY_DOWNLOADS)
            ?: throw IllegalStateException(strings.createFailed())
        if (!touchable(fallback)) {
            runCatching { resolver.delete(fallback, null, null) }
            throw IllegalStateException(strings.createFailed())
        }
        return fallback
    }

    private fun insertDownload(name: String, relativePath: String): Uri? = runCatching {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, RemotePath.guessMime(name))
            put(MediaStore.Downloads.RELATIVE_PATH, relativePath)
        }
        resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
    }.getOrNull()

    /** 探一次能否真的写入（同时把 0 字节文件落地，后续的截断/追加模式才有对象）。 */
    private fun touchable(uri: Uri): Boolean =
        runCatching { resolver.openOutputStream(uri)?.use { } != null }.getOrDefault(false)

    /** 从 SAF URI 取显示名与大小；取不到大小返回 -1（进度显示为不确定）。 */
    private fun queryNameSize(uri: Uri): Pair<String, Long> {
        val fallback = uri.lastPathSegment?.substringAfterLast('/') ?: "file"
        return runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                ?.use { c ->
                    if (c.moveToFirst()) {
                        val n = if (!c.isNull(0)) c.getString(0) else fallback
                        val s = if (!c.isNull(1)) c.getLong(1) else -1L
                        n to s
                    } else null
                }
        }.getOrNull() ?: (fallback to -1L)
    }

    companion object {
        /** 默认下载子目录（系统「下载」之下）。 */
        const val DEFAULT_SUBDIR = "Moke"
    }
}
