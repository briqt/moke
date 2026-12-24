package com.briqt.moke.ui

import android.content.Context
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.EffectiveTarget
import com.briqt.moke.core.uniffi.HostKeys
import com.briqt.moke.core.uniffi.OperationId
import com.briqt.moke.core.uniffi.PreviewMode
import com.briqt.moke.core.uniffi.PreviewTextKind
import com.briqt.moke.core.uniffi.SaveReason
import com.briqt.moke.core.uniffi.SaveResult
import com.briqt.moke.core.uniffi.SaveStage
import com.briqt.moke.core.uniffi.newFilePreviewFormat
import com.briqt.moke.core.uniffi.previewMode
import com.briqt.moke.core.uniffi.sameConnectionTarget
import com.briqt.moke.core.uniffi.sameTargetButForLogin
import com.briqt.moke.core.uniffi.tmuxBinding
import com.briqt.moke.core.uniffi.tmuxVerified
import com.briqt.moke.localized
import com.briqt.moke.data.FilesSort
import com.briqt.moke.data.HostSummary
import com.briqt.moke.data.NetworkSummary
import com.briqt.moke.data.Route
import com.briqt.moke.data.RouteUnavailable
import com.briqt.moke.data.TmuxTargetStamp
import com.briqt.moke.data.routeSpec
import com.briqt.moke.net.NetworkCuts
import com.briqt.moke.net.NetworkRecovery
import com.briqt.moke.net.RecoveryKind
import com.briqt.moke.net.connectFailureText
import com.briqt.moke.net.networkRecovery
import com.briqt.moke.terminal.FILE_RETIREMENT_MILLIS
import com.briqt.moke.terminal.KnownHosts
import com.briqt.moke.terminal.TermSession
import com.briqt.moke.terminal.binding
import com.briqt.moke.terminal.core
import com.briqt.moke.terminal.TerminalDirectory
import com.briqt.moke.terminal.TmuxBinding
import com.briqt.moke.terminal.TmuxConnection
import com.briqt.moke.terminal.TmuxObserverCapability
import com.briqt.moke.terminal.TmuxPaneSnapshot
import com.briqt.moke.terminal.TmuxPresence
import com.briqt.moke.terminal.TmuxProbeKind
import com.briqt.moke.terminal.TmuxScope
import com.briqt.moke.terminal.TmuxUiState
import com.briqt.moke.terminal.sameInstance
import com.briqt.moke.terminal.sftp.DecodedText
import com.briqt.moke.terminal.sftp.DirectoryPreviewException
import com.briqt.moke.terminal.sftp.FileOrigin
import com.briqt.moke.terminal.sftp.FileRoute
import com.briqt.moke.terminal.sftp.LineEnding
import com.briqt.moke.terminal.sftp.RemoteEntry
import com.briqt.moke.terminal.sftp.OtherServerException
import com.briqt.moke.terminal.sftp.RemoteFileContent
import com.briqt.moke.terminal.sftp.RemoteFileSnapshot
import com.briqt.moke.terminal.sftp.RemoteListing
import com.briqt.moke.terminal.sftp.RenameValidation
import com.briqt.moke.terminal.sftp.SaveReply
import com.briqt.moke.terminal.sftp.KernelFiles
import com.briqt.moke.terminal.sftp.TextCharset
import com.briqt.moke.terminal.sftp.UploadDestination
import com.briqt.moke.terminal.sftp.ViewerFormat
import com.briqt.moke.terminal.sftp.fileRoute
import com.briqt.moke.terminal.sftp.isLiveServerSftpStatus
import com.briqt.moke.terminal.sftp.isMissingSftpPath
import com.briqt.moke.terminal.sftp.isValidEntryName
import com.briqt.moke.terminal.sftp.validateEntryRename
import com.briqt.moke.MokeApplication
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Captured before the document picker opens. No generated toString may expose connection secrets. */
class UploadTarget internal constructor(
    val hostId: String,
    val destination: UploadDestination,
    internal val operation: Long,
    /** The listing the files were to go to. */
    internal val origin: FileOrigin,
) {
    private val listed get() = checkNotNull(origin.directory)
    /** As it was shown. */
    val directory: String get() = listed.path
    /** Where the files go, however long that takes: a link on the way to [directory] may lead elsewhere by then. */
    val place: String get() = listed.own
    /** What [place] has to lead to when they arrive, if the server told. */
    internal val folder: String? get() = listed.leads
}

class UploadInspection internal constructor(
    val target: UploadTarget,
    val names: List<String>,
    val confirmedTargets: Map<String, com.briqt.moke.terminal.sftp.SftpAttributes>,
) {
    val clashes = confirmedTargets.keys.toList()
}
data class UploadConflict(val uris: List<android.net.Uri>, val names: List<String>, val inspection: UploadInspection? = null)

/** A failure never replaces an already displayed directory with a fictional empty listing. */
data class FilesUiState(
    val host: HostSummary? = null,
    val path: String = "",
    val entries: List<RemoteEntry> = emptyList(),
    /** Where [path] and [entries] were read. */
    val origin: FileOrigin? = null,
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
    /** Another number for every document that is opened, wherever it is. An editor is only ever that of one of them. */
    val opened: Long = 0,
    val active: Boolean = false,
    val path: String = "",
    val name: String = "",
    /** Where [path] was found. Once it was read this names its server, and it is read again from there only. */
    val origin: FileOrigin? = null,
    /** The server that listed it. Read at once it comes from wherever the page is; read later, only from there. */
    internal val listedBy: HostKeys? = null,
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
    val savingId: Long? = null,
    val saveError: String = "",
    val pendingSave: EditorSave? = null,
    val editRevision: Long = 0,
    val unsettled: UnsettledSave? = null,
    val sharingId: Long? = null,
    val documentRevision: Int = 0,
    /** Saves that reached the file. After each one the editor compares and discards edits against its content. */
    val savedCount: Int = 0,
    /** The user confirmed loading a file between the soft and hard preview limit; refresh/retry keep it. */
    val previewConfirmed: Boolean = false,
    /** Streaming progress while loading; negative when unknown. */
    val loadedBytes: Long = -1L,
    val totalBytes: Long = -1L,
) {
    val saving: Boolean get() = savingId != null
    /** Undone to the opened text, a draft shows no change while the file may hold what was sent. */
    val unsaved: Boolean get() = dirty || unsettled != null
    val canSave: Boolean get() = unsaved && !saving && (unsettled != null || content?.snapshot?.evidence != null)
    val sharingExternal: Boolean get() = sharingId != null
}

/** What a page of files is attached to, or why there is none. */
internal data class FilesConfig(
    val host: HostSummary,
    val jump: HostSummary? = null,
    val network: NetworkSummary? = null,
    val refusal: String? = null,
    val recovery: NetworkRecovery? = null,
    val networkEpoch: Long = 0L,
    val binding: OperationId? = null,
    /** The only server these files may come from. */
    val server: HostKeys? = null,
) {
    val destination = UploadDestination.from(host, jump, network)
    val target = EffectiveTarget(host.routeSpec(), jump?.routeSpec(), network?.routeSpec())
    val targetStamp: String = TmuxTargetStamp.of(host, jump, network)

    /** Whether a page attached with this is what [saved] would be attached with now. */
    fun reaches(saved: FileRoute): Boolean = refusal == null && networkEpoch == saved.epoch &&
        (network == null || binding == saved.root) && saved.target != null &&
        sameConnectionTarget(target, saved.target)
}

/** Counts over all places, since the same editor page shows documents of several. */
private val openings = AtomicLong()

/** One independent SFTP connection per open page. Transfers own separate connections. */
class FilesController(context: Context, private val scope: CoroutineScope, private val onElsewhere: () -> Unit = {}) {
    private val appContext = context.applicationContext
    private val _state = MutableStateFlow(FilesUiState())
    val state: StateFlow<FilesUiState> = _state.asStateFlow()
    private val _viewerState = MutableStateFlow(FileViewerUiState())
    val viewerState: StateFlow<FileViewerUiState> = _viewerState.asStateFlow()
    private val work = FilesWork<KernelFiles>()
    private val pendingRecovery = java.util.concurrent.ConcurrentHashMap.newKeySet<FilesWork.Page<KernelFiles>>()
    /** Copies handed to other applications, each with the page that made it; deleted when this page closes. */
    private val sharedCopies = mutableListOf<Pair<KernelFiles, File>>()
    private var job: Job? = null
    private var viewerJob: Job? = null
    private val saves = AtomicLong()
    private var configuration: FilesConfig? = null
    var terminalPreviewSessionId: String? = null
        private set
    private var cwdSource: TermSession? = null
    /** Whether the listing has no page, or one that leads elsewhere, as after a login a save went through. */
    val isPaused: Boolean get() = _state.value.host != null && (!work.isAttached() || configuration?.let(::moves) == true)
    val canAutoRefresh: Boolean get() = work.isAttached() && _state.value.canUpload
    val attached: Boolean get() = work.isAttached()
    private val _activeNetwork = MutableStateFlow<String?>(null)
    /** The network the attached page goes through, connected or not. */
    internal val activeNetwork: StateFlow<String?> = _activeNetwork.asStateFlow()

    /** The entries never come without who gave them, and only from the server these files belong to, once that is known. */
    private fun FilesUiState.listed(path: String, listing: RemoteListing): FilesUiState {
        configuration?.server?.let { if (listing.origin.server != it) throw OtherServerException(appContext.localized(R.string.session_other_server)) }
        return copy(path = path, entries = listing.entries, origin = listing.origin)
    }

    /** The session these files belong to got to its [server] since. What another one listed is let go, and a document read there unless it was changed: that is saved where it came from. */
    internal fun holdTo(server: HostKeys) {
        val config = configuration?.takeIf { it.server == null && it.refusal == null } ?: return
        configuration = config.copy(server = server)
        val origin = _state.value.origin
        if (origin.hasServer() && origin?.server != server) forgetListing(R.string.session_other_server)
        val document = _viewerState.value
        val from = document.origin?.server?.takeIf { document.origin.hasServer() } ?: document.listedBy
        if (document.active && from != null && from != server && !document.unsaved && !document.saving) {
            viewerJob?.cancel()
            cleanupViewerContent(document.content)
            // It is read again where the session is.
            _viewerState.update {
                it.copy(origin = it.origin?.let { found -> FileOrigin(found.target, server) }, listedBy = null, loading = false, refreshing = false,
                    content = null, recovery = null, error = appContext.localized(R.string.session_other_server))
            }
        }
    }

    /** Something of [host] is about to be opened, once it is known where that leads. */
    internal fun expect(host: HostSummary) { _state.value = FilesUiState(host = host, loading = true) }

    internal fun open(config: FilesConfig, from: TermSession? = null) {
        close()
        cwdSource = from
        connect(config, from, preserve = false)
    }

    /**
     * Lists again. The caller resolves the route again before, so a deleted network is never silently reused. An open
     * document keeps the page it is on, and the listing beside it stays there too.
     */
    internal fun retry(config: FilesConfig) {
        if (terminalPreviewSessionId != null) return
        val document = _viewerState.value
        if (document.active && work.isAttached()) return _state.value.let { navigate(it.path, it.origin) }
        if (document.saving) return
        val preserve = _state.value.host?.id == config.host.id
        if (!preserve) cwdSource = null
        val retryFrom = if (preserve && _state.value.path.isBlank()) cwdSource else null
        disconnect()
        connect(config, retryFrom, preserve)
    }

    /** Gives the connection back and keeps what is shown, for [revisit]. */
    fun leave() {
        if (disconnect() == null) return
        _state.update { it.copy(loading = false, browsingActive = false) }
        // Nothing went wrong with what was being read: it is read once the document is looked at again.
        _viewerState.update { if (it.active && it.content == null) it.copy(error = "", recovery = null) else it }
    }

    /** Whether the document was left before it was read. */
    val unread: Boolean get() = _viewerState.value.let { it.active && it.content == null && !it.loading && it.error.isBlank() }

    /** It cannot be read after all. */
    fun unreadable() = _viewerState.update { if (it.active && it.content == null && !it.loading) it.copy(error = ended()) else it }

    /**
     * Back after [leave]: a document is left as it is, and a listing is read again, in the directory [from] is in by now
     * if that is another one than it was.
     */
    internal fun revisit(config: FilesConfig, from: TermSession?) {
        if (_viewerState.value.active) {
            resume(config, forDocument = true)
            if (unread) retryViewer()
            return
        }
        disconnect()
        cwdSource = from
        connect(config, from, preserve = true)
    }

    private fun same(a: EffectiveTarget?, b: EffectiveTarget?) = if (a == null || b == null) a == b else sameConnectionTarget(a, b)

    /** Whether the text of [origin] may be taken [here]. A login to the tailnet since is let pass, so only [Verified] may follow. */
    private fun leadsBack(origin: FileOrigin, here: EffectiveTarget?) =
        here != null && sameTargetButForLogin(origin.target, here, origin.server)

    /** Whether a page with [config] would lead away from what is listed. */
    private fun moves(config: FilesConfig) =
        config.refusal == null && _state.value.path.isNotBlank() && !same(_state.value.origin?.target, config.target)

    /** Whether the page leads to [origin], where a path was found. Says so if not: a dialog may have held it since. */
    private fun admits(origin: EffectiveTarget?, forDocument: Boolean = false): Boolean =
        same(origin, configuration?.target) || refused(forDocument)

    private fun refused(forDocument: Boolean): Boolean {
        if (!forDocument || !_viewerState.value.active) onElsewhere()
        else _viewerState.update { it.copy(loading = false, refreshing = false, error = appContext.localized(R.string.viewer_other_target), recovery = null) }
        return false
    }

    /**
     * The only way to use the attached page. A remote path is used where it was found, [origin], or not at all. What is
     * under way is cancelled only after this: a use that is refused leaves it alone.
     */
    private fun begin(origin: EffectiveTarget?, forDocument: Boolean = false): FilesWork.Ticket<KernelFiles>? =
        if (work.isAttached() && admits(origin, forDocument)) work.begin(forDocument) else null

    /** The same for what is known to come from a certain server. What this gives goes there or nowhere. */
    private fun begin(origin: FileOrigin): Verified? =
        if (work.isAttached() && (leadsBack(origin, configuration?.target) || refused(forDocument = true))) work.begin(forDocument = true)?.let { Verified(it, origin.server) } else null

    /** Whether the open document is known to come from a certain server, which it is read again from, also after a login. */
    val documentHasServer: Boolean get() = _viewerState.value.origin.hasServer()
    private fun FileOrigin?.hasServer() = this != null && server.target.isNotEmpty()

    /** To read a document of [origin]: from its server only, once that is known. */
    private fun reading(origin: FileOrigin?): Reading? =
        if (origin != null && origin.hasServer()) begin(origin)
        else begin(origin?.target, forDocument = true)?.let { Reading(it, configuration?.server) }

    /** Reads one file. It hands out neither the page nor its ticket: with a [server] nothing else may be done with them. */
    private open inner class Reading(private val ticket: FilesWork.Ticket<KernelFiles>, private val server: HostKeys?) {
        suspend fun read(path: String, confirmed: Boolean, onProgress: (Long, Long) -> Unit, loaded: (RemoteFileContent) -> Unit) =
            use { it.inspectAndRead(path, confirmed, onProgress, server).also(loaded) }
        suspend fun readTail(path: String): RemoteFileContent.TailText = use { it.readTail(path, server) }
        fun commit(update: () -> Unit): Boolean = work.commit(ticket, update)
        fun notice(): String? = ticket.page.connection.consumeNotice()
        protected suspend fun <T> use(action: suspend (KernelFiles) -> T): T = work.execute(ticket, action)
    }

    /** A use of the page that may have come through a login since, and is turned away from any server but [server]. */
    private inner class Verified(private val ticket: FilesWork.Ticket<KernelFiles>, private val server: HostKeys) : Reading(ticket, server) {
        /** Tells this use of the page from any other. */
        val operation = ticket.operation
        suspend fun save(request: EditorSave, text: DecodedText, answers: ULong?): SaveReply =
            use { it.saveTextFile(request.path, request.expected, request.body, text, request.reviewOnly, server, answers) }
        suspend fun export(path: String, name: String, made: (File) -> Unit): File =
            use { it.exportShared(path, name, server).also(made) }
        /** Takes over a copy it made, which goes with the page. Returns whether the page still is the current one. */
        fun keep(copy: File): Boolean = commit { synchronized(sharedCopies) { sharedCopies.add(ticket.page.connection to copy) } }
        fun fail(failure: Throwable) = fail(ticket, failure)
    }

    /**
     * Reattach after returning from recovery, without replaying listing or any failed operation. A listing of another
     * place is not kept: it is loaded as if opened again. [forDocument] leaves that until the listing is shown.
     */
    internal fun resume(config: FilesConfig, forDocument: Boolean = false) {
        val previous = _state.value
        if (previous.host?.id != config.host.id) return
        val reconnect = _viewerState.value.recovery?.kind == RecoveryKind.RETRY
        if (!reconnect && configuration == config && work.isAttached() && !moves(config)) return
        disconnect()
        if (moves(config) && !forDocument) connect(config, null, preserve = true) else bind(config, previous, loading = false)
    }

    /** Bind the session target, on the [server] the session is on, and let the viewer perform the first remote read. */
    fun openTerminalViewer(source: TermSession, route: Route.Ok, path: String, server: HostKeys) {
        close()
        terminalPreviewSessionId = source.id
        val config = FilesConfig(route.host, route.jump, route.network, null, null, source.scopeKey.networkEpoch, source.fileBinding)
        bind(config, FilesUiState(), loading = false)
        openDocument(path, path.trimEnd('/').substringAfterLast('/'), FileOrigin(source.target, server))
    }

    private fun bind(config: FilesConfig, previous: FilesUiState, loading: Boolean): FilesWork.Ticket<KernelFiles>? {
        configuration = config
        _state.value = previous.copy(
            host = config.host, origin = if (previous.path.isBlank() && config.refusal == null) FileOrigin(config.target) else previous.origin,
            loading = loading && config.refusal == null, error = config.refusal.orEmpty(), browsingActive = false,
            recovery = if (config.refusal != null) config.recovery else null,
            loginNetwork = config.recovery?.takeIf { config.refusal != null && it.kind == RecoveryKind.LOGIN_NETWORK }?.network,
        )
        if (config.refusal != null) return null
        val ticket = work.attach(KernelFiles(config.host, config.jump, appContext, config.network, config.networkEpoch, config.binding))
        work.commit(ticket) { _state.update { it.copy(browsingActive = true) } }
        _activeNetwork.value = config.network?.id
        // The caller read the route before; its network may have been revoked since.
        (appContext as MokeApplication).kernelHost.networkCuts.value?.let(::cut)
        return ticket.takeIf(work::current)
    }

    private fun connect(config: FilesConfig, from: TermSession?, preserve: Boolean) {
        val moved = preserve && moves(config)
        if (moved) {
            cwdSource = null
            onElsewhere()
        }
        val previous = if (preserve && !moved) _state.value else FilesUiState()
        val ticket = bind(config, previous, loading = true) ?: return
        // A session opened to another place knows nothing about directories here.
        val hinting = from?.takeIf { same(it.target, config.target) }
        job = scope.launch {
            val pane = hinting?.let { refreshTerminalPane(it, config.targetStamp, config.networkEpoch) }
            operation(ticket, { connection ->
                val ops = object : InitialDirectoryOps<RemoteListing> {
                    override suspend fun ensureConnected() = connection.ensureConnected()
                    override suspend fun canonicalize(path: String): String = connection.canonicalize(path)
                    override suspend fun list(path: String): RemoteListing = connection.list(path)
                    override suspend fun homePath(): String = connection.homePath()
                }
                resolveInitialDirectory(
                    ops = ops,
                    previousPath = previous.path,
                    previousTerminalPath = previous.terminalPath,
                    resolveHint = { hinting?.let { resolveSessionCwdHint(it, connection, config, pane) } },
                )
            }) { state, resolved ->
                state.listed(resolved.path, resolved.listing).copy(terminalPath = resolved.terminalPath)
            }
        }
    }

    fun navigate(path: String, origin: FileOrigin?) {
        val ticket = beginOperation(origin) ?: return
        job = scope.launch {
            operation(ticket, { connection ->
                val target = path.ifBlank { connection.homePath() }
                target to connection.list(target)
            }) { state, (target, listing) -> state.listed(target, listing) }
        }
    }

    /** A background refresh must never resurrect a paused connection using an old configuration. */
    fun refresh() {
        if (canAutoRefresh) _state.value.let { navigate(it.path, it.origin) }
    }

    suspend fun mkdir(name: String, origin: FileOrigin?): Boolean {
        val cleaned = name.trim()
        if (!validDirectoryName(name)) return false
        return mutateAndRefreshDir(origin) { s, from -> s.mkdir(from, cleaned) }
    }

    suspend fun createFile(rawName: String, origin: FileOrigin?): Boolean {
        if (!isValidEntryName(rawName)) return false
        val cleaned = rawName.trim()
        val ticket = beginChange(origin) ?: return false
        val from = checkNotNull(origin)
        val dir = checkNotNull(from.directory).path
        return try {
            val (snapshot, place, listing) = withContext(Dispatchers.IO) {
                work.execute(ticket) { s ->
                    val (created, place) = s.createEmptyFile(from, cleaned)
                    Triple(created, place, runCatching { s.list(dir) })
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
                        it.listed(dir, listing.getOrThrow()).copy(
                            loading = false,
                            error = "",
                            notice = notice,
                            loginNetwork = null,
                            recovery = null,
                        )
                    }
                    if (editableFormat != null && !_viewerState.value.saving) {
                        viewerJob?.cancel()
                        viewerJob = null
                        oldViewerContent = _viewerState.value.content
                        val content = RemoteFileContent.Text(
                            snapshot = snapshot,
                            format = editableFormat,
                            decoded = DecodedText("", TextCharset.UTF_8, hasBom = false, lineEnding = LineEnding.LF),
                            origin = place,
                        )
                        _viewerState.value = FileViewerUiState(
                            opened = openings.incrementAndGet(),
                            active = true,
                            path = snapshot.path,
                            name = snapshot.name,
                            origin = place,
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
            is RenameValidation.Valid -> mutateAndRefreshDir(entry.origin) { s, _ -> s.renameEntry(entry, v.newName) }
        }
    }

    suspend fun delete(entry: RemoteEntry): Boolean = mutateAndRefreshDir(entry.origin) { s, _ -> s.deleteEntry(entry) }

    /**
     * The place may be the same by its settings and another machine by now, so a change goes to the server of [origin]
     * only, and there to the directory that was listed.
     */
    private suspend fun mutateAndRefreshDir(origin: FileOrigin?, mutate: suspend (KernelFiles, FileOrigin) -> Unit): Boolean {
        val ticket = beginChange(origin) ?: return false
        val from = checkNotNull(origin)
        val dir = checkNotNull(from.directory).path
        return try {
            val listing = withContext(Dispatchers.IO) {
                work.execute(ticket) { s ->
                    mutate(s, from)
                    // The mutation succeeded. A failed refresh must not invite a duplicate mutation.
                    runCatching { s.list(dir) }
                }
            }
            if (listing.isFailure) {
                fail(ticket, listing.exceptionOrNull()!!)
                work.current(ticket)
            } else work.commit(ticket) {
                _state.update { it.listed(dir, listing.getOrThrow()).copy(loading = false, notice = ticket.page.connection.consumeNotice().orEmpty()) }
            }
        } catch (t: CancellationException) { throw t }
        catch (t: Throwable) { fail(ticket, t); false }
    }

    fun openViewer(entry: RemoteEntry) =
        openDocument(entry.path, entry.name, entry.origin?.let { FileOrigin(it.target) }, entry.origin?.server)

    internal fun openDocument(path: String, name: String, origin: FileOrigin?, listedBy: HostKeys? = null) {
        viewerJob?.cancel()
        cleanupViewerContent(_viewerState.value.content)
        _viewerState.value = FileViewerUiState(
            opened = openings.incrementAndGet(),
            active = true,
            path = path,
            name = name,
            origin = origin,
            listedBy = listedBy,
            loading = true,
        )
        loadViewerCurrentPath()
    }

    /** Reads the file again. Only an open editor has a draft to protect; what a crashed one left in doubt stays until the file was read. */
    fun retryViewer() {
        val cur = _viewerState.value
        if (!cur.active || cur.path.isBlank() || cur.saving || cur.docMode == DocViewMode.EDIT && cur.unsaved) return
        viewerJob?.cancel()
        cleanupViewerContent(cur.content)
        _viewerState.update {
            // Read at last, it comes from the server that listed it, whoever is at the address by now.
            val origin = if (it.origin == null || it.origin.hasServer() || it.listedBy == null) it.origin else FileOrigin(it.origin.target, it.listedBy)
            it.copy(origin = origin, loading = true, refreshing = false, error = "", pendingSave = null, recovery = null, content = null,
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
        loadViewerCurrentPath(asked = cur.content)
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
        _viewerState.update { it.copy(pendingSave = null, error = "") }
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
        _viewerState.update { it.copy(refreshing = true, error = "", saveError = "", recovery = null, loadedBytes = -1L, totalBytes = -1L) }
        val confirmed = cur.previewConfirmed
        val progress = progressReporter()
        // The page is taken before this returns if it is attached, whatever the scope runs on.
        viewerJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val self = kotlin.coroutines.coroutineContext[Job]
            val unownedLoaded = AtomicReference<RemoteFileContent?>(null)
            var oldToCleanup: RemoteFileContent? = null
            val reading = again(cur.origin, ::reading) ?: return@launch
            try {
                val loaded = withContext(Dispatchers.IO) {
                    reading.read(targetPath, confirmed, progress, unownedLoaded::set)
                }
                val committed = reading.commit {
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
                            origin = loaded.origin ?: prev.origin,
                            docMode = nextMode,
                            modeBeforeEdit = nextMode,
                            dirty = false,
                            canUndo = false,
                            canRedo = false,
                            pendingSave = null, unsettled = null,
                            documentRevision = prev.documentRevision + 1,
                        )
                    }
                    (loaded as? RemoteFileContent.Text)?.let { seen(it.snapshot, it.origin) }
                }
                if (committed) {
                    unownedLoaded.set(null)
                }
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                val rec = t.networkRecovery()
                reading.commit {
                    val notice = reading.notice()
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
        t is OtherServerException && terminalPreviewSessionId != null -> appContext.localized(R.string.terminal_preview_other_server)
        isMissingSftpPath(t) -> appContext.localized(R.string.viewer_file_missing, path)
        else -> t.connectFailureText(appContext)
    }

    /** [asked] is the question that this answers. It is asked again if there is no page to load from. */
    private fun loadViewerCurrentPath(asked: RemoteFileContent? = null) {
        val cur = _viewerState.value
        val targetPath = cur.path
        val confirmed = cur.previewConfirmed
        val progress = progressReporter()
        viewerJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val self = kotlin.coroutines.coroutineContext[Job]
            val unownedLoaded = AtomicReference<RemoteFileContent?>(null)
            var oldToCleanup: RemoteFileContent? = null
            // A page that ended is attached again only for a known server. The first look is taken on the one it was opened on.
            val reading = if (cur.origin.hasServer() && configuration?.refusal == null) again(cur.origin, ::reading) else reading(cur.origin)
            if (reading == null) {
                _viewerState.update {
                    if (!it.active) return@update it
                    val refusal = configuration?.refusal.orEmpty()
                    it.copy(
                        loading = false,
                        error = it.error.ifBlank { refusal.ifBlank { appContext.localized(R.string.session_connect_failed) } },
                        recovery = it.recovery ?: configuration?.recovery,
                        content = asked, previewConfirmed = confirmed && asked == null,
                    )
                }
                return@launch
            }
            try {
                val loaded = withContext(Dispatchers.IO) {
                    reading.read(targetPath, confirmed, progress, unownedLoaded::set)
                }
                val committed = reading.commit {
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
                            origin = loaded.origin ?: prev.origin,
                            docMode = initialMode,
                            modeBeforeEdit = initialMode,
                            dirty = false,
                            canUndo = false,
                            canRedo = false,
                            pendingSave = null, unsettled = null, saveError = "",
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
                reading.commit {
                    val notice = reading.notice()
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
        if (!cur.active || cur.path.isBlank() || cur.loading || cur.refreshing || cur.unsaved || cur.saving) return
        viewerJob?.cancel()
        val keepMounted = cur.content is RemoteFileContent.TailText
        _viewerState.update {
            if (keepMounted) it.copy(refreshing = true, error = "", saveError = "", recovery = null)
            else it.copy(loading = true, refreshing = false, error = "", saveError = "", recovery = null)
        }
        viewerJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val self = kotlin.coroutines.coroutineContext[Job]
            var oldToCleanup: RemoteFileContent? = null
            val reading = again(cur.origin, ::reading) ?: return@launch
            try {
                val tail = withContext(Dispatchers.IO) { reading.readTail(cur.path) }
                reading.commit {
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
                            origin = tail.origin ?: prev.origin,
                            docMode = DocViewMode.SOURCE,
                            modeBeforeEdit = DocViewMode.SOURCE,
                            dirty = false,
                            pendingSave = null, unsettled = null,
                            documentRevision = prev.documentRevision + 1,
                        )
                    }
                }
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                val rec = t.networkRecovery()
                reading.commit {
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
            if (prev.saving || (mode == DocViewMode.EDIT &&
                (prev.loading || prev.refreshing || prev.content?.snapshot?.evidence == null))
            ) return@update prev
            val beforeEdit = if (mode == DocViewMode.EDIT && prev.docMode != DocViewMode.EDIT) prev.docMode else prev.modeBeforeEdit
            // The editor is left for another mode only once its edits were given up.
            if (mode != DocViewMode.EDIT) prev.leaveEditor(
                mode, appContext.localized(R.string.sftp_save_refresh), appContext.localized(R.string.sftp_save_look),
            )
            else prev.copy(docMode = mode, modeBeforeEdit = beforeEdit, saveError = "", recovery = null, pendingSave = null)
        }
    }

    fun viewerSavedShown(savedCount: Int) =
        _viewerState.update { it.savedShown(savedCount, appContext.localized(R.string.sftp_save_refresh)) }

    fun viewerEditorLost() = _viewerState.update { it.editorLost() }

    fun toggleViewerWrap() {
        _viewerState.update { it.copy(wrapLines = !it.wrapLines) }
    }

    fun updateViewerEditorState(savedCount: Int, dirty: Boolean, canUndo: Boolean, canRedo: Boolean) {
        _viewerState.update {
            it.editorChanged(savedCount, dirty, canUndo, canRedo)
        }
    }

    fun clearViewerSaveError() {
        _viewerState.update { if (it.content == null) it.copy(saveError = "") else it.copy(saveError = "", error = "", recovery = null) }
    }

    /** The user is back from what a stopped save led to. Whether that helped shows when they save again. */
    fun viewerRecoveryClosed() = _viewerState.update {
        it.copy(saveError = if (it.unsaved) appContext.saveAgain(it.unsettled, R.string.sftp_save_retry) else "", error = "", recovery = null)
    }

    fun dismissViewerConflict(requestId: Long) {
        _viewerState.update { if (it.pendingSave?.id == requestId) it.copy(pendingSave = null) else it }
    }

    fun confirmViewerConflictOverwrite(requestId: Long) {
        val pending = _viewerState.value.confirmation(requestId) ?: return
        submitSave(pending.body, pending)
    }

    fun saveViewerText(newContent: String) = submitSave(newContent, null)

    private fun submitSave(body: String, confirmation: EditorSave?) {
        val cur = _viewerState.value
        val text = cur.content as? RemoteFileContent.Text ?: return
        if (!cur.active || cur.saving || cur.loading || cur.refreshing || !cur.unsaved ||
            cur.docMode != DocViewMode.EDIT || !text.decoded.canEdit || cur.pendingSave !== confirmation
        ) return
        val evidence = confirmation?.expected ?: cur.unsettled?.expected ?: text.snapshot.evidence ?: return
        val origin = text.origin ?: return
        val request = EditorSave(
            saves.incrementAndGet(), cur.path, cur.documentRevision, cur.editRevision, body, evidence,
            reviewOnly = confirmation == null && cur.unsettled != null,
        )
        // Claimed before anything is waited for: a second tap finds the first save under way.
        if (!_viewerState.compareAndSet(cur, cur.copy(savingId = request.id, saveError = "", recovery = null, pendingSave = null))) return
        viewerJob?.cancel()
        viewerJob = scope.launch {
            val self = kotlin.coroutines.coroutineContext[Job]
            try {
                var used: Verified? = null
                var stopped: Exception? = null
                val reply = try {
                    val page = pageFor(origin, confirmation).also { used = it }
                    withContext(Dispatchers.IO) { page.save(request, text.decoded, confirmation?.asked) }
                } catch (failure: Exception) {
                    // Nothing was written. A cancelled job means the document is gone, not that the page ended.
                    currentCoroutineContext().ensureActive()
                    stopped = failure
                    SaveReply(SaveResult.NotWritten(SaveStage.VERIFY, SaveReason.Failed, false))
                }
                val result = reply.result
                val message = appContext.saveMessage(result, stopped, cur.unsettled, request.reviewOnly)
                // Logging in leads back to the same place. Edited settings would not: the draft could not follow them.
                val recovery = stopped?.networkRecovery()
                    ?.takeIf { it.kind == RecoveryKind.LOGIN_NETWORK || it.kind == RecoveryKind.VIEW_NETWORK }
                fun FileViewerUiState.finish(attached: Boolean) = finishSave(
                    request, reply, message, attached,
                    appContext.saveAgain(cur.unsettled, R.string.sftp_save_again), appContext.localized(R.string.sftp_save_ahead),
                    recovery,
                )
                var refresh = false
                val attached = used?.commit {
                    val before = _viewerState.value
                    val after = before.finish(attached = true)
                    _viewerState.value = after
                    refresh = after.savedCount != before.savedCount
                    if (refresh && result is SaveResult.Committed) seen(checkNotNull(after.content).snapshot, origin)
                } == true
                if (!attached) _viewerState.update { it.finish(attached = false) }
                if (refresh && _state.value.path.isNotBlank() && !isPaused) refreshDirectorySilently(_state.value.path)
            } finally {
                if (viewerJob === self) viewerJob = null
            }
        }
    }

    /**
     * Sees to it that there is a page for something of the host, which [leads] tells a target of. One that ended, or whose network was logged out or
     * in since, is replaced where it is: the document stays, and the listing until it is shown again. [answer] is what the
     * user said to a question, which a new page cannot take, nor one that is asked about another draft. Nothing is dialed
     * here.
     */
    private suspend fun attachFor(hostId: String, answer: EditorSave?, elsewhere: Int, leads: (EffectiveTarget?) -> Boolean) {
        val before = configuration
        val saved = (appContext as MokeApplication).fileRoute(hostId)
        currentCoroutineContext().ensureActive()
        if (configuration !== before) throw CancellationException("Another page was opened")
        val route = saved.route
        if (route == Route.Loading || route is Route.Unreadable) throw RouteUnavailable(hostId, route)
        if (route !is Route.Ok || !leads(saved.target)) {
            throw IOException(appContext.localized(elsewhere))
        }
        val current = work.isAttached() && configuration?.reaches(saved) == true
        if (answer != null && (!current || _viewerState.value.editRevision != answer.editRevision)) throw IOException(appContext.localized(R.string.sftp_save_answer_stale))
        if (!current) {
            // The job that asks for the page outlives the one it replaces.
            val asking = viewerJob
            viewerJob = null
            disconnect()
            viewerJob = asking
            bind(FilesConfig(route.host, route.jump, route.network, null, null, saved.epoch, saved.root, before?.server), _state.value, loading = false)
        }
    }

    /** The page a save of a text read from [origin] goes to. */
    private suspend fun pageFor(origin: FileOrigin, answer: EditorSave?): Verified {
        attachFor(origin.target.host.id, answer, R.string.sftp_save_other_target) { leadsBack(origin, it) }
        return begin(origin) ?: throw IOException(appContext.localized(R.string.session_connect_failed))
    }

    /**
     * Takes up again what was found at [origin], on a page that is attached again if it ended. Nowhere else is read
     * instead: null once it is shown why not.
     */
    private suspend fun <T> again(origin: FileOrigin?, begin: (FileOrigin?) -> T?): T? = try {
        when {
            work.isAttached() -> begin(origin)
            // The listing stays, so only what belongs to it brings back a page.
            _viewerState.value.active || same(origin?.target, _state.value.origin?.target) -> {
                val from = checkNotNull(origin)
                attachFor(from.target.host.id, null, R.string.viewer_other_target) { leadsBack(from, it) }
                begin(from) ?: throw IOException(appContext.localized(R.string.session_connect_failed))
            }
            else -> null.also { refused(forDocument = false) }
        }
    } catch (t: CancellationException) { throw t }
    catch (t: Throwable) {
        val text = t.connectFailureText(appContext)
        if (!_viewerState.value.active) _state.update { it.copy(error = text, recovery = t.networkRecovery()) }
        else _viewerState.update {
            val stopped = it.copy(loading = false, refreshing = false, recovery = t.networkRecovery())
            if (it.content == null) stopped.copy(error = text) else stopped.copy(saveError = text)
        }
        null
    }

    /** A copy of what was found at [origin], from the server it was found on, whoever is at the address by now. */
    suspend fun downloadForExternalApp(remotePath: String, fileName: String, origin: FileOrigin?): File? =
        withContext(Dispatchers.Main.immediate) {
            if (_viewerState.value.let { it.active && (it.loading || it.refreshing || it.saving) }) return@withContext null
            if (origin == null) return@withContext null.also { refused(forDocument = true) }
            val page = again(origin) { begin(origin) } ?: return@withContext null
            _viewerState.update { if (it.active) it.copy(sharingId = page.operation) else it }
            // Keep ownership across the return from IO. Only the current page can take the copy.
            val accepted = AtomicReference<File?>(null)
            try {
                val file = withContext(Dispatchers.IO) { page.export(remotePath, fileName, accepted::set) }
                val delivered = page.keep(file)
                if (delivered) accepted.set(null)
                file.takeIf { delivered }
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                if (_viewerState.value.active) {
                    val base = t.connectFailureText(appContext)
                    page.commit { _viewerState.update { it.copy(saveError = base, recovery = t.networkRecovery()) } }
                } else {
                    page.fail(t)
                }
                null
            } finally {
                // Refresh can invalidate delivery while the same viewer still owns this share.
                _viewerState.update { if (it.sharingId == page.operation) it.copy(sharingId = null) else it }
                accepted.getAndSet(null)?.let { file ->
                    withContext(NonCancellable + Dispatchers.IO) { (appContext as MokeApplication).viewerFiles.discard(file) }
                }
            }
        }

    fun closeViewer() {
        viewerJob?.cancel()
        viewerJob = null
        val prev = _viewerState.value
        cleanupViewerContent(prev.content)
        _viewerState.value = FileViewerUiState()
    }

    /** Corrects the entry of a file that was read or written at [origin], if it is known to be the server that listed it. */
    private fun seen(file: RemoteFileSnapshot, origin: FileOrigin?) = _state.update { dir ->
        if (origin?.server != dir.origin?.server || !same(origin?.target, dir.origin?.target)) dir
        else dir.copy(entries = dir.entries.map { if (it.path == file.path) it.copy(size = file.size, mtime = file.mtime) else it })
    }

    private fun refreshDirectorySilently(dir: String) {
        // What is on its way is newer, or where the user went meanwhile.
        if (_state.value.loading) return
        val ticket = begin(_state.value.origin?.target) ?: return
        job = scope.launch {
            try {
                val listing = withContext(Dispatchers.IO) {
                    work.execute(ticket) { s -> s.list(dir) }
                }
                work.commit(ticket) {
                    _state.update { it.listed(dir, listing).copy(loading = false) }
                }
            } catch (t: CancellationException) {
                throw t
            } catch (_: Throwable) {
                // Silent post-save refresh failure keeps the already updated local snapshot intact.
            }
        }
    }

    private fun cleanupViewerContent(content: RemoteFileContent?) {
        val file = when (content) {
            is RemoteFileContent.BitmapImage -> content.localCacheFile
            is RemoteFileContent.PdfDocument -> content.localCacheFile
            is RemoteFileContent.SvgImage -> content.localCacheFile
            is RemoteFileContent.LargeText -> content.localCacheFile
            else -> return
        }
        runCatching { (appContext as? MokeApplication)?.viewerFiles?.discard(file) ?: file.delete() }
    }

    /** Canonicalize and list in one operation; failure leaves both the directory and prompt intact. */
    suspend fun goto(raw: String, origin: FileOrigin?): Boolean {
        val cleaned = raw.trim()
        if (!validRemotePath(raw)) return false
        val ticket = beginOperation(origin) ?: return false
        return operation(ticket, { s ->
            val target = s.canonicalize(cleaned)
            target to s.list(target)
        }) { state, (target, listing) -> state.listed(target, listing) }
    }

    /** For a change to what [origin] lists. Where nothing is listed yet, nothing can be changed. */
    private fun beginChange(origin: FileOrigin?): FilesWork.Ticket<KernelFiles>? =
        if (origin != null && origin.directory == null) null else beginOperation(origin)

    private fun beginOperation(origin: FileOrigin?): FilesWork.Ticket<KernelFiles>? {
        val ticket = begin(origin?.target) ?: return null
        job?.cancel()
        job = null
        work.commit(ticket) { _state.update { it.copy(loading = true, error = "", notice = "", loginNetwork = null, recovery = null) } }
        return ticket
    }

    private suspend fun <T> operation(
        ticket: FilesWork.Ticket<KernelFiles>, action: suspend (KernelFiles) -> T,
        success: (FilesUiState, T) -> FilesUiState,
    ): Boolean = try {
        val result = withContext(Dispatchers.IO) { work.execute(ticket, action) }
        work.commit(ticket) {
            val notice = ticket.page.connection.consumeNotice().orEmpty()
            _state.update { success(it, result).copy(loading = false, error = "", notice = notice, loginNetwork = null, recovery = null) }
        }
    } catch (t: CancellationException) { throw t }
    catch (t: Throwable) { fail(ticket, t); false }

    /** What is listed, or about to be, is of a machine that may be gone. It is not kept, nor is what was asked about it. [why] is shown. */
    private fun forgetListing(why: Int) {
        work.endListing()
        cwdSource = null
        _state.update {
            it.copy(path = "", entries = emptyList(), terminalPath = "", loading = false, origin = configuration?.let { c -> FileOrigin(c.target) },
                error = appContext.localized(why))
        }
    }

    /**
     * The key recorded as [id] was cleared to trust another one, which says nothing about what the old one listed.
     * Returns whether that ended a listing.
     */
    fun keyCleared(id: String): Boolean {
        val hops = listOfNotNull(configuration?.host, configuration?.jump)
        val listing = _state.value.let { it.path.isNotBlank() || it.loading }
        if (!listing || hops.none { KnownHosts.idOf(it.host, it.port, it.fingerprintNamespace) == id }) return false
        forgetListing(R.string.files_listing_key_cleared)
        return true
    }

    /** One error exit for open, navigation, path input and mutation failures. */
    private fun fail(ticket: FilesWork.Ticket<KernelFiles>, t: Throwable) {
        val recovery = t.networkRecovery()
        work.commit(ticket) {
            val notice = ticket.page.connection.consumeNotice()
            if (t is OtherServerException) forgetListing(if (configuration?.server == null) R.string.files_listing_other_key else R.string.session_other_server)
            val base = if (t is InvalidUploadNames) appContext.localized(R.string.files_upload_name_invalid)
                else if (t is OtherServerException) _state.value.error
                else t.connectFailureText(appContext)
            _state.update { it.copy(
                loading = false, error = withConnectionNotice(base, notice), notice = "",
                recovery = recovery, loginNetwork = recovery?.takeIf { it.kind == RecoveryKind.LOGIN_NETWORK }?.network,
            ) }
        }
    }

    fun clearError() = _state.update { it.copy(error = "", loginNetwork = null, recovery = null) }

    /** A download dials for itself, so the page may have ended. */
    fun captureDownloadTarget(origin: EffectiveTarget?): UploadDestination? {
        val config = configuration ?: return null
        if (config.refusal == null) return config.destination.takeIf { admits(origin) }
        _state.update { it.copy(error = config.refusal, recovery = config.recovery) }
        return null
    }

    /**
     * Capture before launching the document picker; returning null grants no upload permission. [directory] is the one
     * shown with the button.
     */
    fun captureUploadTarget(directory: String, origin: FileOrigin?): UploadTarget? {
        val state = _state.value
        val config = configuration?.takeIf { it.refusal == null && it.host.id == state.host?.id } ?: return null
        if (!admits(origin?.target) || origin?.directory == null || !state.canUpload || state.path != directory) return null
        val ticket = begin(origin.target) ?: return null
        return UploadTarget(config.host.id, config.destination, ticket.operation, origin)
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
            val observed = withContext(Dispatchers.IO) {
                work.inspectEntries(ticket, captured) { s, name -> s.inspectUpload(target.origin, name) }
            } ?: return null
            if (!isUploadTargetCurrent(target)) null else UploadInspection(target, captured, observed)
        } catch (t: CancellationException) { throw t }
        catch (t: Throwable) { fail(ticket, t); null }
    }

    private fun detach(): FilesWork.Page<KernelFiles>? {
        job?.cancel()
        job = null
        // A save under way may be replacing the page itself. Otherwise it ends with it, and only its own result says
        // whether the file was written.
        if (!_viewerState.value.saving) viewerJob?.let { reading ->
            reading.cancel()
            viewerJob = null
            _viewerState.update {
                if (!it.active || !it.loading && !it.refreshing) it
                else it.copy(loading = false, refreshing = false, error = if (it.content == null) it.error.ifBlank { ended() } else it.error)
            }
        }
        _viewerState.update { it.copy(pendingSave = null, sharingId = null) }
        _activeNetwork.value = null
        // Closing never blocks and runs on without this controller's scope, which may be gone already; its
        // prompts end here.
        return work.detachPage()?.also { it.connection.close() }
    }

    /** Refresh can replace a page before its last connection has returned its lease. */
    private fun disconnect(): FilesWork.Page<KernelFiles>? {
        val old = detach() ?: return null
        pendingRecovery.add(old)
        observeRetirement(old, old.connection.retired)
        return old
    }

    /**
     * Lets go of the page if its network was revoked under it. Everything shown stays, unsaved edits included,
     * and nothing reconnects by itself. A page on another network or of a later epoch is not touched.
     */
    internal fun cut(cuts: NetworkCuts) {
        if (work.snapshot()?.page?.connection?.endedBy(cuts) != true) return
        disconnect()
        _state.update { it.copy(loading = false, browsingActive = false, error = it.error.ifBlank { ended() }) }
        _viewerState.update { if (it.active && it.content == null && !it.saving) it.copy(loading = false, error = it.error.ifBlank { ended() }) else it }
    }

    private fun ended() = appContext.localized(R.string.session_connect_failed)

    private fun observeRetirement(old: FilesWork.Page<KernelFiles>, result: Deferred<Boolean>) {
        scope.launch {
            work.closeAndDrain(old)
            if (result.await()) pendingRecovery.remove(old)
        }
    }

    /** A timeout leaves the page available to the next recovery request. Its cleanup keeps running. */
    suspend fun pauseForRecovery(timeoutMillis: Long = FILE_RETIREMENT_MILLIS, networkId: String? = null): Boolean {
        val detached = disconnect()
        val target = networkId ?: configuration?.recovery?.network?.id ?: configuration?.network?.id
            ?: detached?.connection?.networkId
        _state.update { it.copy(loading = false, browsingActive = false) }
        val pending = pendingRecovery.filter { it.connection.networkId == target }
        val complete = withTimeoutOrNull(timeoutMillis) {
            pending.all { old ->
                work.closeAndDrain(old)
                val previous = old.connection.retired
                val result = old.connection.retirement(retry = old !== detached)
                if (result !== previous) observeRetirement(old, result)
                val ready = result.await()
                if (ready) pendingRecovery.remove(old)
                ready
            }
        } == true
        return complete && !work.isAttached()
    }

    /** Ends the page; safe to call when its scope is already cancelled. */
    fun close() {
        cleanupViewerContent(_viewerState.value.content)
        _viewerState.value = FileViewerUiState()
        detach()
        pendingRecovery.clear()
        configuration = null
        terminalPreviewSessionId = null
        cwdSource = null
        _state.value = FilesUiState()
        val copies = synchronized(sharedCopies) { sharedCopies.toList().also { sharedCopies.clear() } }
        copies.forEach { (page, file) -> page.discard(file) }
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
            from.tmux.refresh()
        } catch (t: CancellationException) { throw t }
        catch (_: Exception) { return null }
        if (from.scopeKey.networkEpoch != expectedEpoch) return null
        return TerminalPathProbe.capturePane(from.scopeKey, actualTargetStamp, from.tmuxState.value)
    }

    /**
     * Resolves a session-scoped CWD hint across 3 tiers (verified tmux pane -> witnessed observer shell ->
     * connection-local OSC 7 hint). Caller falls back to Tier 4 (`homePath()`) when null or invalid.
     */
    private suspend fun resolveSessionCwdHint(
        from: TermSession,
        connection: KernelFiles,
        config: FilesConfig,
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
                val shellPath = connection.probeWitnessedShellCwd(nonce, expectedOwner)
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

internal interface InitialDirectoryOps<L> {
    suspend fun ensureConnected()
    suspend fun canonicalize(path: String): String
    suspend fun list(path: String): L
    suspend fun homePath(): String
}

internal data class InitialDirectoryResult<L>(
    val path: String,
    val listing: L,
    val terminalPath: String,
)

/**
 * Connects once first (propagating auth/TOFU/network/cancellation failures without catching),
 * then tries any candidate CWD hint and falls back to `homePath()` ONLY on live server SFTP status
 * failures (deleted directory, regular file, permission denied, nested container path) or invalidated hint.
 */
internal suspend fun <L> resolveInitialDirectory(
    ops: InitialDirectoryOps<L>,
    previousPath: String,
    previousTerminalPath: String,
    resolveHint: suspend () -> Pair<String, () -> Boolean>?,
): InitialDirectoryResult<L> {
    ops.ensureConnected()
    val stays = previousPath.isNotBlank()
    // Without knowing where the terminal was there is no telling whether it has moved.
    val candidate = if (stays && previousTerminalPath.isBlank()) null else resolveHint()
    val hintPath = candidate?.first?.takeIf { it.isNotBlank() }
    if (hintPath != null) {
        val stillCurrent = candidate.second
        try {
            val canonical = ops.canonicalize(hintPath)
            if (stillCurrent() && !(stays && canonical == previousTerminalPath)) {
                return InitialDirectoryResult(canonical, ops.list(canonical), canonical)
            }
        } catch (t: Throwable) {
            if (!isLiveServerSftpStatus(t)) throw t
        }
    }
    if (stays) return InitialDirectoryResult(previousPath, ops.list(previousPath), previousTerminalPath)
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
        val observation = snapshot.observation.core()
        if (!snapshot.verified || !tmuxVerified(observation, binding.owner.nonce, true, binding.server.socketPath)) return null
        val observed = tmuxBinding(source.core(), observation)?.binding()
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
