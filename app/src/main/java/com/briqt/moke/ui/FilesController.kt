package com.briqt.moke.ui

import android.content.Context
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.PreviewMode
import com.briqt.moke.core.uniffi.PreviewTextKind
import com.briqt.moke.core.uniffi.newFilePreviewFormat
import com.briqt.moke.core.uniffi.previewMode
import com.briqt.moke.localized
import com.briqt.moke.data.FilesSort
import com.briqt.moke.data.HostSummary
import com.briqt.moke.data.NetworkSummary
import com.briqt.moke.data.Route
import com.briqt.moke.data.TmuxTargetStamp
import com.briqt.moke.net.NetworkRecovery
import com.briqt.moke.net.RecoveryKind
import com.briqt.moke.net.connectFailureText
import com.briqt.moke.net.networkRecovery
import com.briqt.moke.terminal.TermSession
import com.briqt.moke.terminal.TerminalDirectory
import com.briqt.moke.terminal.TmuxBinding
import com.briqt.moke.terminal.TmuxConnection
import com.briqt.moke.terminal.TmuxObserverCapability
import com.briqt.moke.terminal.TmuxPaneSnapshot
import com.briqt.moke.terminal.TmuxCoordinatorRules
import com.briqt.moke.terminal.TmuxPresence
import com.briqt.moke.terminal.TmuxProbeKind
import com.briqt.moke.terminal.TmuxScope
import com.briqt.moke.terminal.TmuxUiState
import com.briqt.moke.terminal.sameInstance
import com.briqt.moke.terminal.sftp.DecodedText
import com.briqt.moke.terminal.sftp.DirectoryPreviewException
import com.briqt.moke.terminal.sftp.LineEnding
import com.briqt.moke.terminal.sftp.RemoteEntry
import com.briqt.moke.terminal.sftp.RemoteFileContent
import com.briqt.moke.terminal.sftp.RemotePath
import com.briqt.moke.terminal.sftp.RenameValidation
import com.briqt.moke.terminal.sftp.SaveOutcome
import com.briqt.moke.terminal.sftp.SftpSession
import com.briqt.moke.terminal.sftp.TextCharset
import com.briqt.moke.terminal.sftp.UploadDestination
import com.briqt.moke.terminal.sftp.ViewerFormat
import com.briqt.moke.terminal.sftp.isLiveServerSftpStatus
import com.briqt.moke.terminal.sftp.isMissingSftpPath
import com.briqt.moke.terminal.sftp.isValidEntryName
import com.briqt.moke.terminal.sftp.validateEntryRename
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Captured before the document picker opens. No generated toString may expose connection secrets. */
class UploadTarget internal constructor(
    val hostId: String,
    val directory: String,
    val destination: UploadDestination,
    internal val operation: Long,
)

class UploadInspection internal constructor(val target: UploadTarget, val names: List<String>, val clashes: List<String>)
data class UploadConflict(val uris: List<android.net.Uri>, val names: List<String>, val inspection: UploadInspection? = null)

/** A failure never replaces an already displayed directory with a fictional empty listing. */
data class FilesUiState(
    val host: HostSummary? = null,
    val path: String = "",
    val entries: List<RemoteEntry> = emptyList(),
    val loading: Boolean = false,
    val error: String = "",
    val notice: String = "",
    val terminalPath: String = "",
    val loginNetwork: NetworkSummary? = null,
    val recovery: NetworkRecovery? = null,
    /** A lazy browsing connection is attached; this does not imply that SSH has connected yet. */
    val browsingActive: Boolean = false,
) {
    val canUpload: Boolean get() = browsingActive && !loading && path.isNotBlank() && error.isBlank()
}

typealias DocViewMode = PreviewMode

data class FileViewerUiState(
    val active: Boolean = false,
    val path: String = "",
    val name: String = "",
    val loading: Boolean = false,
    val refreshing: Boolean = false,
    val error: String = "",
    val recovery: NetworkRecovery? = null,
    val content: RemoteFileContent? = null,
    val docMode: DocViewMode = DocViewMode.SOURCE,
    val modeBeforeEdit: DocViewMode = DocViewMode.SOURCE,
    val wrapLines: Boolean = true,
    val dirty: Boolean = false,
    val canUndo: Boolean = false,
    val canRedo: Boolean = false,
    val saving: Boolean = false,
    val saveError: String = "",
    val conflictRequestId: Long = 0,
    val conflictPendingContent: String? = null,
    val sharingExternal: Boolean = false,
    val savedAtLeastOnce: Boolean = false,
    val documentRevision: Int = 0,
    val savedCount: Int = 0,
    /** The user confirmed loading a file between the soft and hard preview limit; refresh/retry keep it. */
    val previewConfirmed: Boolean = false,
    /** Streaming progress while loading; negative when unknown. */
    val loadedBytes: Long = -1L,
    val totalBytes: Long = -1L,
)

/** One independent SFTP connection per open page. Transfers own separate connections. */
class FilesController(context: Context, private val scope: CoroutineScope) {
    private val appContext = context.applicationContext
    private val _state = MutableStateFlow(FilesUiState())
    val state: StateFlow<FilesUiState> = _state.asStateFlow()
    private val _viewerState = MutableStateFlow(FileViewerUiState())
    val viewerState: StateFlow<FileViewerUiState> = _viewerState.asStateFlow()
    private val work = FilesWork<SftpSession>()
    private var job: Job? = null
    private var viewerJob: Job? = null
    private data class Configuration(
        val host: HostSummary,
        val jump: HostSummary?,
        val network: NetworkSummary?,
        val refusal: String?,
        val recovery: NetworkRecovery?,
        val networkEpoch: Long = 0L,
    ) {
        val destination = UploadDestination.from(host, jump, network)
        val targetStamp: String = TmuxTargetStamp.of(host, jump, network)
    }
    private var configuration: Configuration? = null
    var terminalPreviewSessionId: String? = null
        private set
    private var cwdSource: TermSession? = null
    val isPaused: Boolean get() = _state.value.host != null && !work.isAttached()
    val canAutoRefresh: Boolean get() = work.isAttached() && _state.value.canUpload && !_viewerState.value.active

    fun open(
        host: HostSummary, jumpHost: HostSummary?, network: NetworkSummary?, from: TermSession?,
        refusal: String? = null, refusalRecovery: NetworkRecovery? = null,
        networkEpoch: Long = 0L,
    ) {
        close()
        cwdSource = from
        connect(Configuration(host, jumpHost, network, refusal, refusalRecovery, networkEpoch), from, preserve = false)
    }

    /** Caller resolves the route again before retrying; never silently reuse a deleted network. */
    fun retry(
        host: HostSummary, jumpHost: HostSummary?, network: NetworkSummary?, refusal: String? = null,
        refusalRecovery: NetworkRecovery? = null, networkEpoch: Long = 0L,
    ) {
        // A directory refresh may finish after navigation to a terminal preview.
        if (terminalPreviewSessionId != null) return
        val preserve = _state.value.host?.id == host.id
        if (!preserve) cwdSource = null
        val retryFrom = if (preserve && _state.value.path.isBlank()) cwdSource else null
        disconnect()
        connect(Configuration(host, jumpHost, network, refusal, refusalRecovery, networkEpoch), retryFrom, preserve)
    }

    /** Reattach after returning from recovery, without replaying listing or any failed operation. */
    fun resume(
        host: HostSummary, jumpHost: HostSummary?, network: NetworkSummary?, refusal: String? = null,
        refusalRecovery: NetworkRecovery? = null, networkEpoch: Long = 0L,
    ) {
        val previous = _state.value
        if (previous.host?.id != host.id) return
        val config = Configuration(host, jumpHost, network, refusal, refusalRecovery, networkEpoch)
        val reconnect = _viewerState.value.recovery?.kind == RecoveryKind.RETRY
        if (!reconnect && configuration == config && work.isAttached()) return
        disconnect()
        bind(config, previous, loading = false)
    }

    /** Bind the session target and let the viewer perform the first remote read. */
    fun openTerminalViewer(source: TermSession, route: Route.Ok, path: String) {
        close()
        terminalPreviewSessionId = source.id
        bind(Configuration(route.host, route.jump, route.network, null, null, source.scopeKey.networkEpoch), FilesUiState(), loading = false)
        openViewerPath(path, path.trimEnd('/').substringAfterLast('/'))
    }

    private fun bind(config: Configuration, previous: FilesUiState, loading: Boolean): FilesWork.Ticket<SftpSession>? {
        configuration = config
        _state.value = previous.copy(
            host = config.host, loading = loading && config.refusal == null, error = config.refusal.orEmpty(), browsingActive = false,
            recovery = if (config.refusal != null) config.recovery else null,
            loginNetwork = config.recovery?.takeIf { config.refusal != null && it.kind == RecoveryKind.LOGIN_NETWORK }?.network,
        )
        if (config.refusal != null) return null
        val ticket = work.attach(SftpSession(config.host, config.jump, appContext, config.network, config.networkEpoch))
        work.commit(ticket) { _state.update { it.copy(browsingActive = true) } }
        return ticket
    }

    private fun connect(config: Configuration, from: TermSession?, preserve: Boolean) {
        val previous = if (preserve) _state.value else FilesUiState()
        val ticket = bind(config, previous, loading = true) ?: return
        job = scope.launch {
            val pane = from?.let { refreshTerminalPane(it, config.targetStamp, config.networkEpoch) }
            operation(ticket, { connection ->
                val ops = object : InitialDirectoryOps<RemoteEntry> {
                    override fun ensureConnected() = connection.ensureConnected()
                    override fun canonicalize(path: String): String = connection.canonicalize(path)
                    override fun list(path: String): List<RemoteEntry> = connection.list(path)
                    override fun homePath(): String = connection.homePath()
                }
                resolveInitialDirectory(
                    ops = ops,
                    previousPath = previous.path,
                    previousTerminalPath = previous.terminalPath,
                    resolveHint = { from?.let { resolveSessionCwdHint(it, connection, config, pane) } },
                )
            }) { state, resolved ->
                state.copy(path = resolved.path, entries = resolved.entries, terminalPath = resolved.terminalPath)
            }
        }
    }

    fun navigate(path: String) {
        val ticket = beginOperation() ?: return
        job = scope.launch {
            operation(ticket, { connection ->
                val target = path.ifBlank { connection.homePath() }
                target to connection.list(target)
            }) { state, (target, entries) -> state.copy(path = target, entries = entries) }
        }
    }

    /** A background refresh must never resurrect a paused connection using an old configuration. */
    fun refresh() {
        if (canAutoRefresh) navigate(_state.value.path)
    }
    fun up() = navigate(RemotePath.parent(_state.value.path))

    suspend fun mkdir(name: String): Boolean {
        val cleaned = name.trim()
        if (!validDirectoryName(name)) return false
        val dir = _state.value.path.ifBlank { return false }
        return mutateAndRefreshDir(dir) { s -> s.mkdir(RemotePath.join(dir, cleaned)) }
    }

    suspend fun createFile(rawName: String): Boolean {
        if (!isValidEntryName(rawName)) return false
        val cleaned = rawName.trim()
        val dir = _state.value.path.ifBlank { return false }
        val ticket = beginOperation() ?: return false
        return try {
            val (snapshot, listing) = withContext(Dispatchers.IO) {
                work.execute(ticket) { s ->
                    val created = s.createEmptyFile(dir, cleaned)
                    created to runCatching { s.list(dir) }
                }
            }
            val editableFormat = editableFormatForNewFile(cleaned)
            var oldViewerContent: RemoteFileContent? = null
            val ok = if (listing.isFailure) {
                fail(ticket, listing.exceptionOrNull()!!)
                work.current(ticket)
            } else {
                work.commit(ticket) {
                    val notice = ticket.page.connection.consumeNotice().orEmpty()
                    _state.update {
                        it.copy(
                            entries = listing.getOrThrow(),
                            loading = false,
                            error = "",
                            notice = notice,
                            loginNetwork = null,
                            recovery = null,
                        )
                    }
                    if (editableFormat != null) {
                        viewerJob?.cancel()
                        viewerJob = null
                        oldViewerContent = _viewerState.value.content
                        val content = RemoteFileContent.Text(
                            snapshot = snapshot,
                            format = editableFormat,
                            decoded = DecodedText("", TextCharset.UTF_8, hasBom = false, lineEnding = LineEnding.LF),
                        )
                        _viewerState.value = FileViewerUiState(
                            active = true,
                            path = snapshot.path,
                            name = snapshot.name,
                            loading = false,
                            content = content,
                            docMode = DocViewMode.EDIT,
                            modeBeforeEdit = defaultDocMode(content),
                            documentRevision = 1,
                        )
                    }
                }
            }
            cleanupViewerContent(oldViewerContent)
            ok
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            fail(ticket, t)
            false
        }
    }

    suspend fun rename(entry: RemoteEntry, rawNewName: String): Boolean {
        return when (val v = validateEntryRename(entry.name, rawNewName)) {
            RenameValidation.Invalid -> false
            RenameValidation.NoOp -> true
            is RenameValidation.Valid -> {
                val dir = _state.value.path.ifBlank { return false }
                mutateAndRefreshDir(dir) { s -> s.renameEntry(dir, entry.name, v.newName) }
            }
        }
    }

    suspend fun delete(entry: RemoteEntry): Boolean {
        val dir = _state.value.path.ifBlank { return false }
        return mutateAndRefreshDir(dir) { s ->
            s.deleteEntry(entry.path, isDir = entry.isDir, isLink = entry.isLink)
        }
    }

    private suspend fun mutateAndRefreshDir(dir: String, mutate: (SftpSession) -> Unit): Boolean {
        val ticket = beginOperation() ?: return false
        return try {
            val listing = withContext(Dispatchers.IO) {
                work.execute(ticket) { s ->
                    mutate(s)
                    // The mutation succeeded. A failed refresh must not invite a duplicate mutation.
                    runCatching { s.list(dir) }
                }
            }
            if (listing.isFailure) {
                fail(ticket, listing.exceptionOrNull()!!)
                work.current(ticket)
            } else work.commit(ticket) {
                _state.update { it.copy(entries = listing.getOrThrow(), loading = false, notice = ticket.page.connection.consumeNotice().orEmpty()) }
            }
        } catch (t: CancellationException) { throw t }
        catch (t: Throwable) { fail(ticket, t); false }
    }

    fun openViewer(entry: RemoteEntry) = openViewerPath(entry.path, entry.name)

    fun openViewerPath(path: String, name: String) {
        viewerJob?.cancel()
        cleanupViewerContent(_viewerState.value.content)
        _viewerState.value = FileViewerUiState(
            active = true,
            path = path,
            name = name,
            loading = true,
        )
        loadViewerCurrentPath()
    }

    fun retryViewer() {
        val cur = _viewerState.value
        if (!cur.active || cur.path.isBlank()) return
        viewerJob?.cancel()
        cleanupViewerContent(cur.content)
        _viewerState.update {
            it.copy(loading = true, refreshing = false, error = "", saveError = "", recovery = null, content = null,
                loadedBytes = -1L, totalBytes = -1L)
        }
        loadViewerCurrentPath()
    }

    /** Confirms loading a file between the soft and hard limit and loads it with progress. */
    fun continueLargePreview() {
        val cur = _viewerState.value
        if (!cur.active || cur.path.isBlank() || cur.content !is RemoteFileContent.ConfirmLargePreview) return
        viewerJob?.cancel()
        _viewerState.update {
            it.copy(previewConfirmed = true, loading = true, refreshing = false, error = "", saveError = "",
                recovery = null, content = null, loadedBytes = -1L, totalBytes = it.content?.snapshot?.size ?: -1L)
        }
        loadViewerCurrentPath()
    }

    /**
     * Stops a confirmed large load and returns to the confirmation card (re-inspected, no body read).
     * Returns false when there is nothing to fall back to; the caller then leaves the viewer.
     */
    fun cancelLargePreview(): Boolean {
        val cur = _viewerState.value
        if (!cur.active || !cur.loading || !cur.previewConfirmed) return false
        viewerJob?.cancel()
        _viewerState.update {
            it.copy(previewConfirmed = false, loading = true, refreshing = false, error = "", recovery = null,
                content = null, loadedBytes = -1L, totalBytes = -1L)
        }
        loadViewerCurrentPath()
        return true
    }

    private val loadGeneration = java.util.concurrent.atomic.AtomicLong(0)

    /** Throttled progress reporter bound to one load; stale loads never write into a newer view. */
    private fun progressReporter(): (Long, Long) -> Unit {
        val generation = loadGeneration.incrementAndGet()
        var lastEmit = 0L
        var finalSent = false
        return { done, total ->
            val now = android.os.SystemClock.uptimeMillis()
            // Throttled to ~10 updates/s; the completed state is reported once even inside the window.
            val final = total > 0 && done >= total && !finalSent
            if (loadGeneration.get() == generation && (now - lastEmit >= 100L || final)) {
                lastEmit = now
                if (final) finalSent = true
                _viewerState.update {
                    if (it.loading || it.refreshing) it.copy(loadedBytes = done, totalBytes = total) else it
                }
            }
        }
    }

    /** Lossless in-place reload: keeps existing viewer content mounted and preserves current view mode. */
    fun refreshViewer() {
        val cur = _viewerState.value
        if (!cur.active || cur.path.isBlank() || cur.loading || cur.refreshing || cur.saving) return
        if (cur.content is RemoteFileContent.TailText) {
            loadViewerTail()
            return
        }
        if (cur.content == null) {
            retryViewer()
            return
        }
        if (cur.docMode == DocViewMode.EDIT) return
        val targetPath = cur.path
        viewerJob?.cancel()
        job?.cancel()
        job = null
        val ticket = work.begin()
        if (ticket == null) {
            _viewerState.update {
                val refusal = configuration?.refusal.orEmpty()
                it.copy(
                    saveError = refusal.ifBlank { appContext.localized(R.string.session_connect_failed) },
                    recovery = configuration?.recovery,
                )
            }
            return
        }
        _viewerState.update { it.copy(refreshing = true, error = "", saveError = "", recovery = null, loadedBytes = -1L, totalBytes = -1L) }
        val confirmed = cur.previewConfirmed
        val progress = progressReporter()
        viewerJob = scope.launch {
            val self = kotlin.coroutines.coroutineContext[Job]
            val unownedLoaded = AtomicReference<RemoteFileContent?>(null)
            var oldToCleanup: RemoteFileContent? = null
            try {
                val loaded = withContext(Dispatchers.IO) {
                    val ioScope = this
                    work.execute(ticket) { s ->
                        s.inspectAndRead(targetPath, appContext.cacheDir, { !ioScope.isActive }, confirmed, progress)
                            .also { unownedLoaded.set(it) }
                    }
                }
                val committed = work.commit(ticket) {
                    _viewerState.update { prev ->
                        if (prev.content !== loaded) {
                            oldToCleanup = prev.content
                        }
                        val nextMode = resolveRefreshedDocMode(prev.content, prev.docMode, loaded)
                        prev.copy(
                            loading = false,
                            refreshing = false,
                            error = "",
                            saveError = "",
                            recovery = null,
                            content = loaded,
                            docMode = nextMode,
                            modeBeforeEdit = nextMode,
                            dirty = false,
                            canUndo = false,
                            canRedo = false,
                            documentRevision = prev.documentRevision + 1,
                        )
                    }
                    val snap = loaded.snapshot
                    _state.update { dirState ->
                        dirState.copy(
                            entries = dirState.entries.map { e ->
                                if (e.path == snap.path) e.copy(size = snap.size, mtime = snap.mtime) else e
                            }
                        )
                    }
                }
                if (committed) {
                    unownedLoaded.set(null)
                }
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                val rec = t.networkRecovery()
                work.commit(ticket) {
                    val notice = ticket.page.connection.consumeNotice()
                    val msg = withConnectionNotice(viewerFailureText(t, targetPath), notice)
                    _viewerState.update {
                        it.copy(
                            refreshing = false,
                            loading = false,
                            saveError = msg,
                            recovery = rec,
                        )
                    }
                }
            } finally {
                if (viewerJob === self) {
                    viewerJob = null
                    _viewerState.update {
                        if (it.loading || it.refreshing) it.copy(loading = false, refreshing = false) else it
                    }
                }
                cleanupViewerContent(oldToCleanup)
                cleanupViewerContent(unownedLoaded.getAndSet(null))
            }
        }
    }

    private fun viewerFailureText(t: Throwable, path: String): String = when {
        t is DirectoryPreviewException -> appContext.localized(R.string.viewer_is_directory)
        isMissingSftpPath(t) -> appContext.localized(R.string.viewer_file_missing, path)
        else -> t.connectFailureText(appContext).ifBlank { t.javaClass.simpleName }
    }

    private fun loadViewerCurrentPath() {
        val targetPath = _viewerState.value.path
        val confirmed = _viewerState.value.previewConfirmed
        job?.cancel()
        job = null
        val ticket = work.begin()
        if (ticket == null) {
            _viewerState.update {
                val refusal = configuration?.refusal.orEmpty()
                it.copy(
                    loading = false,
                    error = refusal.ifBlank { appContext.localized(R.string.session_connect_failed) },
                    recovery = configuration?.recovery,
                )
            }
            return
        }
        val progress = progressReporter()
        viewerJob = scope.launch {
            val self = kotlin.coroutines.coroutineContext[Job]
            val unownedLoaded = AtomicReference<RemoteFileContent?>(null)
            var oldToCleanup: RemoteFileContent? = null
            try {
                val loaded = withContext(Dispatchers.IO) {
                    val ioScope = this
                    work.execute(ticket) { s ->
                        s.inspectAndRead(targetPath, appContext.cacheDir, { !ioScope.isActive }, confirmed, progress)
                            .also { unownedLoaded.set(it) }
                    }
                }
                val committed = work.commit(ticket) {
                    val initialMode = defaultDocMode(loaded)
                    _viewerState.update { prev ->
                        if (prev.content !== loaded) {
                            oldToCleanup = prev.content
                        }
                        prev.copy(
                            loading = false,
                            refreshing = false,
                            error = "",
                            recovery = null,
                            content = loaded,
                            docMode = initialMode,
                            modeBeforeEdit = initialMode,
                            dirty = false,
                            canUndo = false,
                            canRedo = false,
                            documentRevision = prev.documentRevision + 1,
                        )
                    }
                }
                if (committed) {
                    unownedLoaded.set(null)
                }
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                val rec = t.networkRecovery()
                work.commit(ticket) {
                    val notice = ticket.page.connection.consumeNotice()
                    val base = viewerFailureText(t, targetPath)
                    _viewerState.update {
                        it.copy(
                            loading = false,
                            refreshing = false,
                            error = withConnectionNotice(base, notice),
                            recovery = rec,
                        )
                    }
                }
            } finally {
                if (viewerJob === self) {
                    viewerJob = null
                    _viewerState.update {
                        if (it.loading || it.refreshing) it.copy(loading = false, refreshing = false) else it
                    }
                }
                cleanupViewerContent(oldToCleanup)
                cleanupViewerContent(unownedLoaded.getAndSet(null))
            }
        }
    }

    fun loadViewerTail() {
        val cur = _viewerState.value
        if (!cur.active || cur.path.isBlank() || cur.loading || cur.refreshing) return
        viewerJob?.cancel()
        job?.cancel()
        job = null
        val ticket = work.begin() ?: return
        val keepMounted = cur.content is RemoteFileContent.TailText
        _viewerState.update {
            if (keepMounted) it.copy(refreshing = true, error = "", saveError = "", recovery = null)
            else it.copy(loading = true, refreshing = false, error = "", saveError = "", recovery = null)
        }
        viewerJob = scope.launch {
            val self = kotlin.coroutines.coroutineContext[Job]
            var oldToCleanup: RemoteFileContent? = null
            try {
                val tail = withContext(Dispatchers.IO) {
                    val ioScope = this
                    work.execute(ticket) { s ->
                        s.readTail(cur.path) { !ioScope.isActive }
                    }
                }
                work.commit(ticket) {
                    _viewerState.update { prev ->
                        if (prev.content !== tail) {
                            oldToCleanup = prev.content
                        }
                        prev.copy(
                            loading = false,
                            refreshing = false,
                            error = "",
                            saveError = "",
                            content = tail,
                            docMode = DocViewMode.SOURCE,
                            modeBeforeEdit = DocViewMode.SOURCE,
                            dirty = false,
                            documentRevision = prev.documentRevision + 1,
                        )
                    }
                    val snap = tail.snapshot
                    _state.update { dirState ->
                        dirState.copy(
                            entries = dirState.entries.map { e ->
                                if (e.path == snap.path) e.copy(size = snap.size, mtime = snap.mtime) else e
                            }
                        )
                    }
                }
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                val rec = t.networkRecovery()
                work.commit(ticket) {
                    val base = viewerFailureText(t, cur.path)
                    _viewerState.update { it.copy(loading = false, refreshing = false, error = base, recovery = rec) }
                }
            } finally {
                if (viewerJob === self) {
                    viewerJob = null
                    _viewerState.update {
                        if (it.loading || it.refreshing) it.copy(loading = false, refreshing = false) else it
                    }
                }
                cleanupViewerContent(oldToCleanup)
            }
        }
    }

    fun setViewerDocMode(mode: DocViewMode) {
        _viewerState.update { prev ->
            if (mode == DocViewMode.EDIT && (prev.loading || prev.refreshing || prev.saving)) return@update prev
            val beforeEdit = if (mode == DocViewMode.EDIT && prev.docMode != DocViewMode.EDIT) prev.docMode else prev.modeBeforeEdit
            prev.copy(docMode = mode, modeBeforeEdit = beforeEdit, saveError = "")
        }
    }

    fun toggleViewerWrap() {
        _viewerState.update { it.copy(wrapLines = !it.wrapLines) }
    }

    fun updateViewerEditorState(dirty: Boolean, canUndo: Boolean, canRedo: Boolean) {
        _viewerState.update {
            if (!it.active) it else it.copy(dirty = dirty, canUndo = canUndo, canRedo = canRedo)
        }
    }

    fun clearViewerSaveError() {
        _viewerState.update { it.copy(saveError = "", error = if (it.content != null) "" else it.error) }
    }

    fun dismissViewerConflict(requestId: Long) {
        if (_viewerState.value.conflictRequestId != requestId) return
        _viewerState.update { it.copy(conflictPendingContent = null) }
    }

    fun confirmViewerConflictOverwrite(requestId: Long) {
        if (_viewerState.value.conflictRequestId != requestId || work.snapshot()?.operation != requestId) return
        val pending = _viewerState.value.conflictPendingContent ?: return
        saveViewerText(pending, forceOverwrite = true)
    }

    fun saveViewerText(newContent: String, forceOverwrite: Boolean = false) {
        val cur = _viewerState.value
        val textContent = cur.content as? RemoteFileContent.Text ?: return
        if (!cur.active || cur.saving || cur.loading || cur.refreshing || !textContent.decoded.canEdit) return
        viewerJob?.cancel()
        viewerJob = null
        job?.cancel()
        job = null
        val ticket = work.begin()
        if (ticket == null) {
            _viewerState.update { it.copy(saveError = appContext.localized(R.string.session_connect_failed)) }
            return
        }
        _viewerState.update { it.copy(saving = true, saveError = "", conflictPendingContent = null) }
        viewerJob = scope.launch {
            val self = kotlin.coroutines.coroutineContext[Job]
            try {
                val outcome = withContext(Dispatchers.IO) {
                    work.execute(ticket) { s ->
                        s.saveTextFile(
                            snapshot = textContent.snapshot,
                            content = newContent,
                            decodedMeta = textContent.decoded,
                            forceOverwrite = forceOverwrite,
                        )
                    }
                }
                work.commit(ticket) {
                    when (outcome) {
                        is SaveOutcome.Conflict -> {
                            _viewerState.update {
                                it.copy(saving = false, conflictPendingContent = newContent, conflictRequestId = ticket.operation)
                            }
                        }
                        is SaveOutcome.Saved -> {
                            val updatedSnapshot = outcome.snapshot
                            val updatedText = RemoteFileContent.Text(
                                snapshot = updatedSnapshot,
                                format = textContent.format,
                                decoded = textContent.decoded.copy(text = newContent),
                            )
                            _viewerState.update { prev ->
                                prev.copy(
                                    saving = false,
                                    saveError = "",
                                    conflictPendingContent = null,
                                    content = updatedText,
                                    dirty = false,
                                    docMode = prev.modeBeforeEdit,
                                    savedAtLeastOnce = true,
                                    savedCount = prev.savedCount + 1,
                                )
                            }
                            _state.update { dirState ->
                                dirState.copy(
                                    entries = dirState.entries.map { e ->
                                        if (e.path == updatedSnapshot.path) {
                                            e.copy(size = updatedSnapshot.size, mtime = updatedSnapshot.mtime)
                                        } else e
                                    }
                                )
                            }
                        }
                    }
                }
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                work.commit(ticket) {
                    val base = t.connectFailureText(appContext).ifBlank { t.javaClass.simpleName }
                    _viewerState.update { it.copy(saving = false, saveError = base) }
                }
            } finally {
                if (viewerJob === self) {
                    viewerJob = null
                    _viewerState.update { if (it.saving) it.copy(saving = false) else it }
                }
            }
        }
    }

    suspend fun downloadForExternalApp(remotePath: String, fileName: String): File? {
        if (_viewerState.value.let { it.active && (it.loading || it.refreshing || it.saving) }) return null
        val rawSafe = fileName.replace(Regex("[/\\\\\\u0000]"), "_").trim()
        val safeName = if (rawSafe.isEmpty() || rawSafe == "." || rawSafe == "..") "file" else rawSafe
        val parentDir = File(appContext.cacheDir, "shared_readonly/${UUID.randomUUID()}")
        val dest = File(parentDir, safeName)
        job?.cancel()
        job = null
        val ticket = work.begin() ?: return null
        _viewerState.update { if (it.active) it.copy(sharingExternal = true) else it }
        return try {
            withContext(Dispatchers.IO) {
                val ioScope = this
                work.execute(ticket) { s ->
                    s.downloadToFile(remotePath, dest) { !ioScope.isActive }
                    dest
                }
            }
        } catch (t: CancellationException) {
            dest.delete()
            parentDir.delete()
            throw t
        } catch (t: Throwable) {
            dest.delete()
            parentDir.delete()
            if (_viewerState.value.active) {
                val base = t.connectFailureText(appContext).ifBlank { t.javaClass.simpleName }
                _viewerState.update { it.copy(saveError = base) }
            } else {
                fail(ticket, t)
            }
            null
        } finally {
            _viewerState.update { if (it.active) it.copy(sharingExternal = false) else it }
        }
    }

    fun closeViewer() {
        viewerJob?.cancel()
        viewerJob = null
        val prev = _viewerState.value
        cleanupViewerContent(prev.content)
        val needDirRefresh = prev.savedAtLeastOnce
        _viewerState.value = FileViewerUiState()
        if (needDirRefresh && work.isAttached() && _state.value.path.isNotBlank() && _state.value.error.isBlank()) {
            refreshDirectorySilently(_state.value.path)
        }
    }

    private fun refreshDirectorySilently(dir: String) {
        val ticket = work.begin() ?: return
        job = scope.launch {
            try {
                val entries = withContext(Dispatchers.IO) {
                    work.execute(ticket) { s -> s.list(dir) }
                }
                work.commit(ticket) {
                    _state.update { it.copy(entries = entries, loading = false) }
                }
            } catch (t: CancellationException) {
                throw t
            } catch (_: Throwable) {
                // Silent post-save refresh failure keeps the already updated local snapshot intact.
            }
        }
    }

    private fun cleanupViewerContent(content: RemoteFileContent?) {
        when (content) {
            is RemoteFileContent.BitmapImage -> runCatching { content.localCacheFile.delete() }
            is RemoteFileContent.PdfDocument -> runCatching { content.localCacheFile.delete() }
            is RemoteFileContent.SvgImage -> runCatching { content.localCacheFile.delete() }
            is RemoteFileContent.LargeText -> runCatching { content.localCacheFile.delete() }
            else -> Unit
        }
    }

    /** Canonicalize and list in one operation; failure leaves both the directory and prompt intact. */
    suspend fun goto(raw: String): Boolean {
        val cleaned = raw.trim()
        if (!validRemotePath(raw)) return false
        val ticket = beginOperation() ?: return false
        return operation(ticket, { s ->
            val target = s.canonicalize(cleaned)
            target to s.list(target)
        }) { state, (target, entries) -> state.copy(path = target, entries = entries) }
    }

    private fun beginOperation(): FilesWork.Ticket<SftpSession>? {
        job?.cancel()
        job = null
        val ticket = work.begin() ?: return null
        work.commit(ticket) { _state.update { it.copy(loading = true, error = "", notice = "", loginNetwork = null, recovery = null) } }
        return ticket
    }

    private suspend fun <T> operation(
        ticket: FilesWork.Ticket<SftpSession>, action: (SftpSession) -> T,
        success: (FilesUiState, T) -> FilesUiState,
    ): Boolean = try {
        val result = withContext(Dispatchers.IO) { work.execute(ticket, action) }
        work.commit(ticket) {
            val notice = ticket.page.connection.consumeNotice().orEmpty()
            _state.update { success(it, result).copy(loading = false, error = "", notice = notice, loginNetwork = null, recovery = null) }
        }
    } catch (t: CancellationException) { throw t }
    catch (t: Throwable) { fail(ticket, t); false }

    /** One error exit for open, navigation, path input and mutation failures. */
    private fun fail(ticket: FilesWork.Ticket<SftpSession>, t: Throwable) {
        val recovery = t.networkRecovery()
        work.commit(ticket) {
            val notice = ticket.page.connection.consumeNotice()
            val base = if (t is InvalidUploadNames) appContext.localized(R.string.files_upload_name_invalid)
                else t.connectFailureText(appContext).ifBlank { t.javaClass.simpleName }
            _state.update { it.copy(
                loading = false, error = withConnectionNotice(base, notice), notice = "",
                recovery = recovery, loginNetwork = recovery?.takeIf { it.kind == RecoveryKind.LOGIN_NETWORK }?.network,
            ) }
        }
    }

    fun clearError() = _state.update { it.copy(error = "", loginNetwork = null, recovery = null) }

    fun captureDownloadTarget(): UploadDestination? {
        val config = configuration ?: return null
        return config.destination.takeIf { config.refusal == null && work.isAttached() && _state.value.host?.id == config.host.id }
    }

    /** Capture before launching the document picker; returning null grants no upload permission. */
    fun captureUploadTarget(): UploadTarget? {
        val ticket = work.snapshot() ?: return null
        var target: UploadTarget? = null
        work.commit(ticket) {
            val state = _state.value
            val config = configuration
            if (state.canUpload && config != null && config.refusal == null && state.host?.id == config.host.id) {
                target = UploadTarget(config.host.id, state.path, config.destination, ticket.operation)
            }
        }
        return target
    }

    fun isUploadTargetCurrent(target: UploadTarget): Boolean {
        var current = false
        val ticket = work.snapshot()?.takeIf { it.operation == target.operation } ?: return false
        work.commit(ticket) {
            val state = _state.value
            val config = configuration
            current = state.canUpload && config != null && config.refusal == null &&
                state.host?.id == target.hostId && state.path == target.directory &&
                UploadDestination.from(config.host, config.jump, config.network) == target.destination
        }
        return current
    }

    /** No catch-to-empty fallback: missing files and failed/obsolete inspections are distinct. */
    suspend fun inspectUpload(target: UploadTarget, names: List<String>): UploadInspection? {
        if (!isUploadTargetCurrent(target)) return null
        val ticket = work.snapshot()?.takeIf { it.operation == target.operation } ?: return null
        val captured = names.toList()
        return try {
            val clashes = withContext(Dispatchers.IO) {
                work.inspectNames(ticket, captured) { s, name -> s.stat(RemotePath.join(target.directory, name)) != null }
            } ?: return null
            if (!isUploadTargetCurrent(target)) null else UploadInspection(target, captured, clashes)
        } catch (t: CancellationException) { throw t }
        catch (t: Throwable) { fail(ticket, t); null }
    }

    private fun detach(): FilesWork.Page<SftpSession>? {
        job?.cancel()
        job = null
        viewerJob?.cancel()
        viewerJob = null
        return work.detachPage()?.also { it.connection.cancelAuthentication() }
    }
    private fun disconnect() {
        detach()?.let { retired -> scope.launch(Dispatchers.IO) { runCatching { retired.connection.close() } } }
    }

    /** Await the browsing lease's retirement, including resources installed by late blocking IO. */
    suspend fun pauseForRecovery() {
        val retired = detach()
        _state.update { it.copy(loading = false, browsingActive = false) }
        if (retired != null) withContext(NonCancellable + Dispatchers.IO) { work.closeAndDrain(retired) }
    }

    fun close() {
        cleanupViewerContent(_viewerState.value.content)
        _viewerState.value = FileViewerUiState()
        disconnect()
        configuration = null
        terminalPreviewSessionId = null
        cwdSource = null
        _state.value = FilesUiState()
        scope.launch(Dispatchers.IO) { cleanupSharedViewerCaches(appContext.cacheDir) }
    }

    fun sorted(entries: List<RemoteEntry>, sort: FilesSort, showHidden: Boolean): List<RemoteEntry> {
        val visible = if (showHidden) entries else entries.filterNot { it.name.startsWith(".") }
        val cmp = when (sort) {
            FilesSort.NAME -> compareBy<RemoteEntry> { it.name.lowercase() }
            FilesSort.TIME -> compareByDescending { it.mtime }
            FilesSort.SIZE -> compareByDescending { it.size }
        }
        return visible.sortedWith(compareByDescending<RemoteEntry> { it.isDir }.then(cmp))
    }

    private suspend fun refreshTerminalPane(from: TermSession, actualTargetStamp: String, expectedEpoch: Long): TmuxPaneSnapshot? {
        if (!from.dataReady.value || !from.alive.value || from.scopeKey.networkEpoch != expectedEpoch ||
            TerminalPathProbe.capture(from.scopeKey, actualTargetStamp, from.tmuxState.value) == null) return null
        try {
            from.tmuxCoordinator.refresh()
        } catch (t: CancellationException) { throw t }
        catch (_: Exception) { return null }
        if (from.scopeKey.networkEpoch != expectedEpoch) return null
        return TerminalPathProbe.capturePane(from.scopeKey, actualTargetStamp, from.tmuxState.value)
    }

    /**
     * Resolves a session-scoped CWD hint across 3 tiers (verified tmux pane -> witnessed observer shell ->
     * connection-local OSC 7 hint). Caller falls back to Tier 4 (`homePath()`) when null or invalid.
     */
    private fun resolveSessionCwdHint(
        from: TermSession,
        connection: SftpSession,
        config: Configuration,
        capturedPane: TmuxPaneSnapshot?,
    ): Pair<String, () -> Boolean>? {
        fun sessionEligible(): Boolean =
            from.alive.value &&
                from.dataReady.value &&
                !from.tmuxState.value.targetChanged &&
                from.scopeKey.targetStamp == config.targetStamp &&
                from.scopeKey.networkEpoch == config.networkEpoch

        if (!sessionEligible()) return null

        // Tier 1: Verified attached tmux active pane path.
        if (capturedPane != null && !capturedPane.pane.path.isNullOrBlank()) {
            fun paneStillCurrent(): Boolean = sessionEligible() &&
                TerminalPathProbe.stillCurrentPane(
                    capturedPane,
                    TerminalPathProbe.capturePane(from.scopeKey, config.targetStamp, from.tmuxState.value),
                )
            if (paneStillCurrent()) {
                return capturedPane.pane.path to ::paneStillCurrent
            }
        }

        // Query the observed shell directory over the existing SFTP connection.
        val tmuxNow = from.tmuxState.value
        if (tmuxNow.currentBinding == null && tmuxNow.presence !is TmuxPresence.Ended) {
            val tc = from.transport as? TmuxConnection
            val nonce = tc?.tmuxNonce?.takeIf { it.isNotBlank() }
            if (nonce != null && tc.tmuxObserverCapability != TmuxObserverCapability.Unsupported) {
                val expectedOwner = (tmuxNow.presence as? TmuxPresence.Shell)?.owner
                val shellPath = connection.probeWitnessedShellCwd(from.scripts, nonce, expectedOwner)
                fun shellStillCurrent(): Boolean {
                    val latest = from.tmuxState.value
                    return sessionEligible() && latest.currentBinding == null && latest.presence !is TmuxPresence.Ended
                }
                if (!shellPath.isNullOrBlank() && shellStillCurrent()) {
                    return shellPath to ::shellStillCurrent
                }
            }
        }

        // Tier 3: Connection-local OSC 7 file hint (plain SSH without observer.sh / non-Linux).
        if (from.tmuxState.value.currentBinding == null) {
            val oscPath = from.oscFileHint.value?.takeIf { it.isNotBlank() }
            if (oscPath != null && sessionEligible()) {
                return oscPath to { sessionEligible() && from.tmuxState.value.currentBinding == null }
            }
        }

        return null
    }
}

internal interface InitialDirectoryOps<E> {
    fun ensureConnected()
    fun canonicalize(path: String): String
    fun list(path: String): List<E>
    fun homePath(): String
}

internal data class InitialDirectoryResult<E>(
    val path: String,
    val entries: List<E>,
    val terminalPath: String,
)

/**
 * Connects once first (propagating auth/TOFU/network/cancellation failures without catching),
 * then tries any candidate CWD hint and falls back to `homePath()` ONLY on live server SFTP status
 * failures (deleted directory, regular file, permission denied, nested container path) or invalidated hint.
 */
internal fun <E> resolveInitialDirectory(
    ops: InitialDirectoryOps<E>,
    previousPath: String,
    previousTerminalPath: String,
    resolveHint: () -> Pair<String, () -> Boolean>?,
): InitialDirectoryResult<E> {
    ops.ensureConnected()
    if (previousPath.isNotBlank()) {
        return InitialDirectoryResult(previousPath, ops.list(previousPath), previousTerminalPath)
    }
    val candidate = resolveHint()
    val hintPath = candidate?.first?.takeIf { it.isNotBlank() }
    if (hintPath != null) {
        val stillCurrent = candidate.second
        try {
            val canonical = ops.canonicalize(hintPath)
            if (stillCurrent()) {
                val entries = ops.list(canonical)
                return InitialDirectoryResult(canonical, entries, canonical)
            }
        } catch (t: Throwable) {
            if (!isLiveServerSftpStatus(t)) throw t
        }
    }
    val home = ops.homePath()
    return InitialDirectoryResult(home, ops.list(home), "")
}

internal fun <T> selectHostCwdCandidate(
    candidates: List<T>,
    targetStamp: String,
    networkEpoch: Long,
    alive: (T) -> Boolean,
    dataReady: (T) -> Boolean,
    targetChanged: (T) -> Boolean,
    scope: (T) -> TmuxScope,
    lastActivityAt: (T) -> Long,
): T? = candidates.filter { item ->
    val s = scope(item)
    alive(item) && dataReady(item) && !targetChanged(item) &&
        s.targetStamp == targetStamp && s.networkEpoch == networkEpoch
}.maxByOrNull(lastActivityAt)

internal fun selectHostCwdSession(
    sessions: List<TermSession>,
    targetStamp: String,
    networkEpoch: Long,
): TermSession? = selectHostCwdCandidate(
    candidates = sessions,
    targetStamp = targetStamp,
    networkEpoch = networkEpoch,
    alive = { it.alive.value },
    dataReady = { it.dataReady.value },
    targetChanged = { it.tmuxState.value.targetChanged },
    scope = { it.scopeKey },
    lastActivityAt = { it.lastActivityAt },
)

internal fun editableFormatForNewFile(fileName: String): ViewerFormat? = newFilePreviewFormat(fileName)

private fun RemoteFileContent?.textKind(): PreviewTextKind? = when (this) {
    is RemoteFileContent.Text -> PreviewTextKind(format, large = false)
    is RemoteFileContent.LargeText -> PreviewTextKind(format, large = true)
    else -> null
}

internal fun resolveRefreshedDocMode(
    previousContent: RemoteFileContent?,
    previousMode: DocViewMode,
    loaded: RemoteFileContent,
): DocViewMode = previewMode(loaded.textKind(), previousContent.textKind(), previousMode)

internal fun defaultDocMode(content: RemoteFileContent): DocViewMode =
    previewMode(content.textKind(), null, DocViewMode.SOURCE)

/**
 * The working directory for relative paths in [from]'s output, by the same tiers and eligibility as the Files
 * page's starting directory, using only evidence already on the device: the verified tmux pane path (vouching
 * for the screen only while the pane is alone in its window and shows its shell), else the shell's own
 * directory reports (OSC 7). When the Files page would instead probe the shell over a new
 * connection, the answer is null rather than a weaker hint. Never a home or recent directory.
 */
internal fun localDirectoryEvidence(from: TermSession, targetStamp: String): TerminalDirectory? {
    val tmux = from.tmuxState.value
    if (!from.alive.value || !from.dataReady.value || tmux.targetChanged || from.scopeKey.targetStamp != targetStamp) return null
    fun usable(path: String?) = path?.takeIf { it.startsWith('/') && !it.startsWith("//") }
    if (tmux.currentBinding != null) {
        return TerminalPathProbe.capturePane(from.scopeKey, targetStamp, tmux)?.let { TerminalDirectory.pane(it) }
    }
    val tc = from.transport as? TmuxConnection
    val probesShell = tc != null && tmux.presence !is TmuxPresence.Ended && !tc.tmuxNonce.isNullOrBlank() &&
        tc.tmuxObserverCapability != TmuxObserverCapability.Unsupported
    if (probesShell) return null
    return usable(from.oscFileHint.value)?.let { TerminalDirectory.reports(it) }
}

/** A directory hint may cross connections only within the exact source route and witnessed object. */
internal object TerminalPathProbe {
    fun capture(source: TmuxScope, actualTargetStamp: String, state: TmuxUiState): TmuxBinding? {
        if (source.targetStamp != actualTargetStamp || state.targetChanged || !state.canManage) return null
        val snapshot = state.snapshot ?: return null
        val binding = state.currentBinding ?: return null
        if (snapshot.scope != source || binding.scope != source || snapshot.observation.kind != TmuxProbeKind.READY) return null
        // Reuse the coordinator's witness validation rather than add a weaker file-browser variant.
        if (!TmuxCoordinatorRules.verified(snapshot.observation, binding.owner.nonce, true, binding.server.socketPath)) return null
        val observed = TmuxCoordinatorRules.binding(source, snapshot.observation)
        return binding.takeIf { stillCurrent(it, observed) }
    }

    fun stillCurrent(captured: TmuxBinding, current: TmuxBinding?): Boolean = current != null &&
        captured.scope == current.scope && captured.owner == current.owner && captured.client == current.client &&
        captured.session.sameInstance(current.session)

    fun capturePane(source: TmuxScope, actualTargetStamp: String, state: TmuxUiState): TmuxPaneSnapshot? {
        val binding = capture(source, actualTargetStamp, state) ?: return null
        return state.currentPane?.takeIf { stillCurrent(binding, it.binding) }
    }

    fun stillCurrentPane(captured: TmuxPaneSnapshot, current: TmuxPaneSnapshot?): Boolean = current != null &&
        captured.generation <= current.generation && stillCurrent(captured.binding, current.binding) &&
        captured.pane.id == current.pane.id && captured.pane.path == current.pane.path
}

internal fun withConnectionNotice(message: String, notice: String?): String =
    if (notice.isNullOrBlank() || notice == message) message else "$notice\n$message"
